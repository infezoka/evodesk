package com.evolute.evodeck.core.brakelight

import com.evolute.evodeck.core.brakelight.BrakeLightSettings.Companion.ACCEL_CANCEL
import com.evolute.evodeck.core.brakelight.BrakeLightSettings.Companion.DECEL_MAY
import java.util.Locale
import kotlin.math.abs

/**
 * OFF    — мастер-выключатель OFF, kill или 2 сбоя за поездку. Лампа отпущена.
 * ARMED  — готов, лампа отпущена. Ждём decel ≥ порога [BrakeLightSettings.debounceOnMs].
 * ACTIVE — сильная рекуперация, лампа запрошена.
 * HOLD   — сильная рекуперация закончилась (decel < порог − гистерезис), лампа ещё запрошена.
 * FAULT  — сбой актуатора/данных/обратной связи или актуатор недоступен. Лампа отпущена,
 *          защёлкивается до [RegenBrakeLightController.resetFault].
 */
enum class BrakeLightState { OFF, ARMED, ACTIVE, HOLD, FAULT }

/** Срез состояния для UI и журнала. */
data class BrakeLightSnapshot(
    val state: BrakeLightState,
    val reason: String,
    val decel: Double?,
    val speedKmh: Double?,
    val brake: Boolean?,
    val dataAgeMs: Long?,
    /** Что контроллер просит у актуатора. В dry-run в машине ничего не меняется. */
    val requested: Boolean,
    /** Обратная связь реального актуатора; null — источника нет. */
    val feedback: Boolean?,
    val actuatorId: String,
    val actuatorReal: Boolean,
    val actuatorAvailable: Boolean,
    val faultCount: Int,
    val tripped: Boolean,
    val master: Boolean,
    val policy: MarketPolicy,
    /** Почему актуатор недоступен, независимо от мастер-выключателя; null — доступен. */
    val unavailable: String? = null
)

/**
 * Стоп-сигналы при сильной рекуперации: state machine из docs/BRAKE-LIGHTS.md, раздел 4.
 * Чистый Kotlin, без Android и потоков: время приходит параметром `nowMs` (монотонные мс).
 * Вызывать [onSample] на каждый отсчёт и [onTick] по таймеру (50–100 мс).
 * Не потокобезопасен: снаружи вызовы сериализуются (см. BrakeLightRuntime).
 *
 * Fail-safe: любое условие немедленного OFF отпускает лампу без удержания; сбой
 * актуатора или обратной связи — FAULT; недоступный актуатор не вызывается вообще.
 */
class RegenBrakeLightController(
    settings: BrakeLightSettings,
    private val actuator: BrakeLightActuator,
    val log: DecisionLog = DecisionLog()
) {
    val settings: BrakeLightSettings = settings.validated()
    private val est = DecelEstimator(this.settings.windowMs)

    var state: BrakeLightState = BrakeLightState.OFF
        private set
    var reason: String = "мастер-выключатель OFF"
        private set

    // Последний валидный отсчёт.
    private var lastValidMs: Long? = null
    private var invalid = false
    private var speed: Double? = null
    private var power: Double? = null
    private var brake: Boolean? = null
    private var decel: Double? = null
    private var lastNow: Long? = null

    private var candidateSince: Long? = null
    private var episodeSince: Long? = null
    private var holdSince: Long? = null
    private var releasedAt: Long? = null
    private var rearmBlocked = false
    private var staleFromActive = false
    private val activations = ArrayDeque<Long>()

    private var requested = false
    private var requestedAt: Long? = null
    private var lastRenewAt: Long? = null
    private var confirmed = false
    private var killed: String? = null
    private var faultNotCounted = false

    var faultCount: Int = 0
        private set
    var tripped: Boolean = false
        private set

    val lampRequested: Boolean get() = requested

    init {
        val s = this.settings
        val unusable = unusableReason()
        when {
            !s.master -> Unit
            unusable != null -> {
                state = BrakeLightState.FAULT
                reason = unusable
                faultNotCounted = true
            }
            else -> {
                state = BrakeLightState.ARMED
                reason = "мастер-выключатель ON"
            }
        }
        log.add(0L, "init state=$state act=${actuator.id} policy=${s.policy} reason=$reason")
    }

    /** Новый отсчёт. Скорость вне 0…250, NaN или null — отсчёт невалиден (немедленный OFF). */
    fun onSample(speedKmh: Double?, powerKw: Double?, brakePressed: Boolean?, nowMs: Long) {
        val prev = lastNow
        if (prev != null && nowMs < prev) {
            // Время пошло назад: окно и «свежесть» не доверяем.
            est.reset()
            lastValidMs = null
        }
        val v = speedKmh?.takeIf { it.isFinite() && it >= 0.0 && it <= MAX_SPEED_KMH }
        if (v == null) {
            invalid = true
            est.reset()
            decel = null
        } else {
            invalid = false
            est.add(nowMs, v)
            decel = est.decel()
            speed = v
            brake = brakePressed
            power = powerKw?.takeIf { it.isFinite() && abs(it) <= MAX_POWER }
            lastValidMs = nowMs
        }
        step(nowMs)
    }

    /** Таймер: устаревание данных, удержание, maxOn, продление запроса, обратная связь. */
    fun onTick(nowMs: Long) = step(nowMs)

    /** Мастер OFF / kill-файл: отпустить и больше не включаться (новый контроллер — после ручного ON). */
    fun kill(nowMs: Long, why: String) {
        killed = why
        step(nowMs)
    }

    /** Только по действию пользователя: снять FAULT и выключение после 2 сбоев. */
    fun resetFault(nowMs: Long) {
        if (state != BrakeLightState.FAULT && !tripped) return
        log.add(nowMs, "resetFault by user state=$state faults=$faultCount")
        tripped = false
        staleFromActive = false
        rearmBlocked = false
        if (requested) release(nowMs, "resetFault")
        state = BrakeLightState.OFF
        reason = "сброс сбоя"
        step(nowMs)
    }

    fun snapshot(): BrakeLightSnapshot = BrakeLightSnapshot(
        state = state,
        reason = reason,
        decel = decel,
        speedKmh = speed,
        brake = brake,
        dataAgeMs = lastNow?.let { now -> lastValidMs?.let { now - it } },
        requested = requested,
        feedback = if (actuator.hasFeedback) runCatching { actuator.feedback }.getOrNull() else null,
        actuatorId = actuator.id,
        actuatorReal = actuator.isReal,
        actuatorAvailable = actuator.isAvailable,
        faultCount = faultCount,
        tripped = tripped,
        master = settings.master && killed == null,
        policy = settings.policy,
        unavailable = unusableReason()?.removePrefix("недоступно: ")
    )

    // ---------------------------------------------------------------------------------------

    private fun step(now: Long) {
        lastNow = now
        val s = settings

        // 1. Ручные выключатели и выключение после 2 сбоев.
        val off = when {
            !s.master -> "мастер-выключатель OFF"
            killed != null -> "выключено: $killed"
            tripped -> "2 сбоя за поездку: выключено до ручного сброса"
            else -> null
        }
        if (off != null) {
            toOff(now, off)
            return
        }

        // 2. Актуатор. Недоступный не вызываем вообще.
        val unusable = unusableReason()
        if (unusable != null) {
            fault(now, unusable, counted = false)
            return
        }
        if (state == BrakeLightState.FAULT) {
            if (faultNotCounted) {
                transition(now, BrakeLightState.ARMED, "актуатор снова доступен")
            } else {
                if (requested) release(now, "FAULT: повтор отпускания")
                return
            }
        }
        if (state == BrakeLightState.OFF) transition(now, BrakeLightState.ARMED, "мастер-выключатель ON")

        // 3. Обратная связь реального актуатора.
        if (requested && actuator.isReal) {
            val fb = runCatching { actuator.feedback }.getOrNull()
            when {
                fb == true -> confirmed = true
                confirmed -> {
                    fault(now, if (fb == false) "лампа погасла без команды" else "обратная связь пропала")
                    return
                }
                now - (requestedAt ?: now) > s.feedbackTimeoutMs -> {
                    fault(now, "обратная связь не подтвердила лампу за ${s.feedbackTimeoutMs} мс")
                    return
                }
            }
        }

        // 4. Данные.
        val age = lastValidMs?.let { now - it }
        val fresh = !invalid && age != null && age in 0..s.staleMs
        if (fresh) staleFromActive = false
        if (!fresh && staleFromActive && (age == null || age > s.faultStaleMs)) {
            fault(now, "данные пропали во время включения и не вернулись за ${s.faultStaleMs} мс")
            return
        }
        val d = decel
        val staleReason: String? = when {
            invalid -> "нет данных: скорость не пришла или вне диапазона"
            age == null || age < 0 -> "нет данных"
            age > s.staleMs -> "данные устарели: $age мс > ${s.staleMs} мс"
            d == null -> "мало точек для оценки замедления (нужен опрос 10–20 Гц)"
            else -> null
        }
        val sp = speed
        val p = power
        val blocker: String? = staleReason ?: when {
            brake == true -> "педаль тормоза нажата: горят штатные стопы"
            brake == null -> "нет сигнала педали тормоза"
            sp == null || sp < s.minSpeedKmh -> "скорость < ${fmt0(s.minSpeedKmh)} км/ч"
            d!! < ACCEL_CANCEL -> "машина ускоряется"
            s.usePower && p == null -> "нет сигнала мощности"
            s.usePower && p != null && p > 0.0 -> "тяга: мощность > 0"
            else -> null
        }

        when (state) {
            BrakeLightState.ARMED -> armed(now, blocker, d, p)
            BrakeLightState.ACTIVE, BrakeLightState.HOLD -> {
                if (blocker != null) {
                    if (staleReason != null) staleFromActive = true
                    releaseTo(now, blocker)
                    return
                }
                val since = episodeSince ?: now
                if (now - since >= s.maxOnMs) {
                    rearmBlocked = true
                    releaseTo(now, "дольше ${s.maxOnMs} мс: повтор после замедления < $DECEL_MAY")
                    return
                }
                val dd = d!!
                if (state == BrakeLightState.ACTIVE) {
                    if (dd < s.decelOn - s.hysteresis) {
                        transition(now, BrakeLightState.HOLD, "decel ${fmt2(dd)} < ${fmt2(s.decelOn - s.hysteresis)}")
                        holdSince = now
                    }
                    renew(now)
                } else {
                    val hs = holdSince ?: now
                    when {
                        dd >= s.decelOn -> {
                            transition(now, BrakeLightState.ACTIVE, "decel ${fmt2(dd)} снова ≥ ${fmt2(s.decelOn)}")
                            holdSince = null
                            renew(now)
                        }
                        s.policy == MarketPolicy.R13H_STRICT && dd < DECEL_MAY ->
                            releaseTo(now, "R13H_STRICT: decel ${fmt2(dd)} < $DECEL_MAY")
                        now - hs >= s.holdMs -> releaseTo(now, "удержание ${s.holdMs} мс истекло")
                        else -> renew(now)
                    }
                }
            }
            else -> Unit
        }
    }

    private fun armed(now: Long, blocker: String?, d: Double?, p: Double?) {
        val s = settings
        if (blocker != null) {
            candidateSince = null
            if (rearmBlocked && d != null && d < DECEL_MAY) rearmBlocked = false
            reason = blocker
            return
        }
        val dd = d!!
        if (rearmBlocked) {
            if (dd < DECEL_MAY) {
                rearmBlocked = false
                log.add(now, "rearm decel=${fmt2(dd)}")
            } else {
                candidateSince = null
                reason = "после ${s.maxOnMs} мс ждём замедления < $DECEL_MAY"
                return
            }
        }
        val regenOk = !s.usePower || (p != null && p <= -s.regenOnKw)
        if (dd < s.decelOn || !regenOk) {
            candidateSince = null
            reason = if (dd >= s.decelOn) "нет подтверждения рекуперации по мощности"
            else "готов: замедление ${fmt2(dd)} < ${fmt2(s.decelOn)} м/с²"
            return
        }
        val since = candidateSince ?: now.also { candidateSince = it }
        val offFor = releasedAt?.let { now - it }
        when {
            now - since < s.debounceOnMs -> reason = "замедление ${fmt2(dd)} ≥ порога, подтверждение"
            offFor != null && offFor < s.minOffMs -> reason = "пауза после отпускания"
            else -> activate(now, dd)
        }
    }

    private fun activate(now: Long, d: Double) {
        val s = settings
        while (activations.isNotEmpty() && now - activations.first() >= 60_000L) activations.removeFirst()
        if (activations.size >= s.maxActivationsPerMin) {
            fault(now, "больше ${s.maxActivationsPerMin} включений за минуту")
            return
        }
        activations.addLast(now)
        transition(now, BrakeLightState.ACTIVE, "decel ${fmt2(d)} ≥ ${fmt2(s.decelOn)}")
        episodeSince = now
        holdSince = null
        candidateSince = null
        request(now)
    }

    /** Первый запрос: запись в журнал уже сделана в [transition]. */
    private fun request(now: Long) {
        // Считаем, что лампа могла включиться, даже если вызов упадёт: release обязателен.
        if (!requested) {
            requested = true
            requestedAt = now
            confirmed = false
        }
        lastRenewAt = now
        val r = callSet(true)
        if (r != ActuatorResult.Ok) fault(now, "актуатор: ${describe(r)}")
    }

    private fun renew(now: Long) {
        if (!requested) {
            request(now)
            return
        }
        val last = lastRenewAt ?: now
        if (now - last < settings.renewMs) return
        lastRenewAt = now
        val r = callSet(true)
        if (r != ActuatorResult.Ok) fault(now, "актуатор при продлении: ${describe(r)}")
    }

    private fun releaseTo(now: Long, why: String) {
        transition(now, BrakeLightState.ARMED, why)
        episodeSince = null
        holdSince = null
        candidateSince = null
        if (!release(now, why)) fault(now, "актуатор не отпустил лампу")
    }

    /** true — отпущено (или нечего отпускать). Никогда не бросает. */
    private fun release(now: Long, why: String): Boolean {
        if (!requested) return true
        log.add(now, "release reason=$why act=${actuator.id}")
        val r = callSet(false)
        return if (r == ActuatorResult.Ok) {
            requested = false
            requestedAt = null
            lastRenewAt = null
            confirmed = false
            releasedAt = now
            true
        } else {
            log.add(now, "release FAILED res=${describe(r)}")
            false
        }
    }

    private fun toOff(now: Long, why: String) {
        if (state != BrakeLightState.OFF) transition(now, BrakeLightState.OFF, why) else reason = why
        episodeSince = null
        holdSince = null
        candidateSince = null
        release(now, why)
    }

    private fun fault(now: Long, why: String, counted: Boolean = true) {
        // Повтор того же сбоя или пропажа актуатора поверх засчитанного (защёлкнутого) сбоя:
        // состояние не трогаем. Иначе FAULT стал бы «временным», и первый же возврат
        // актуатора перевёл бы его в ARMED без resetFault (docs/BRAKE-LIGHTS.md, 4.2).
        val latched = state == BrakeLightState.FAULT && !faultNotCounted
        if (state == BrakeLightState.FAULT && (reason == why || (latched && !counted))) {
            if (requested) release(now, "FAULT: повтор отпускания")
            return
        }
        transition(now, BrakeLightState.FAULT, why)
        faultNotCounted = !counted
        episodeSince = null
        holdSince = null
        candidateSince = null
        staleFromActive = false
        release(now, "FAULT")
        if (counted) {
            faultCount++
            if (faultCount >= 2 && !tripped) {
                tripped = true
                log.add(now, "tripped: $faultCount сбоя за поездку, выключено до ручного сброса")
            }
        }
    }

    private fun transition(now: Long, to: BrakeLightState, why: String) {
        if (state != to) {
            log.add(
                now,
                "$state->$to reason=$why v=${speed?.let { fmt0(it) } ?: "-"} " +
                    "decel=${decel?.let { fmt2(it) } ?: "-"} brake=${brake?.let { if (it) 1 else 0 } ?: "-"} " +
                    "age=${lastValidMs?.let { "${now - it}ms" } ?: "-"} act=${actuator.id}"
            )
        }
        state = to
        reason = why
    }

    private fun unusableReason(): String? = when {
        !actuator.isAvailable ->
            "недоступно: " + ((actuator as? UnavailableActuator)?.reason ?: "актуатор недоступен")
        actuator.isReal && !actuator.hasFeedback -> "недоступно: у актуатора нет обратной связи"
        else -> null
    }

    private fun callSet(on: Boolean): ActuatorResult =
        try {
            actuator.set(on)
        } catch (t: Throwable) {
            ActuatorResult.Failed("исключение ${t.javaClass.simpleName}: ${t.message}")
        }

    private fun describe(r: ActuatorResult): String = when (r) {
        ActuatorResult.Ok -> "ok"
        ActuatorResult.Timeout -> "нет ответа"
        is ActuatorResult.Failed -> r.reason
    }

    companion object {
        const val MAX_SPEED_KMH = 250.0
        const val MAX_POWER = 1_000.0
        internal fun fmt2(x: Double) = String.format(Locale.US, "%.2f", x)
        internal fun fmt0(x: Double) = String.format(Locale.US, "%.0f", x)
    }
}
