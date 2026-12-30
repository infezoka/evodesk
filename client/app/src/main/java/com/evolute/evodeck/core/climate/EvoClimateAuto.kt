package com.evolute.evodeck.core.climate

import kotlin.math.abs

/**
 * «Авто EvoDeck», версия 1: когда и куда направить воздух. Чистая логика без Android и без записи в машину.
 * Управляет только обдувом (лицо / лицо и ноги / ноги). Описание, причины порогов и ограничения —
 * docs/CLIMATE-AUTO.md. Время везде — монотонные миллисекунды.
 */
object EvoClimateAuto {
    /** Войти в прогрев/охлаждение, когда салон отличается от уставки на столько °C… */
    const val ENTER_C = 3.0
    /** …и выйти, когда разница стала не больше этой. Гистерезис — [ENTER_C] − [EXIT_C] = 2 °C. */
    const val EXIT_C = 1.0
    /** Температура неизвестна: сколько после включения климата держать начальную фазу по уставке. */
    const val START_PHASE_MS = 10 * 60_000L
    const val WARM_SETPOINT_C = 24.0
    const val COOL_SETPOINT_C = 20.0
    /** Обдув держим не меньше. */
    const val HOLD_MS = 5 * 60_000L
    /** Не больше [MAX_SWITCHES] переключений за [WINDOW_MS]. */
    const val MAX_SWITCHES = 4
    const val WINDOW_MS = 60 * 60_000L
    /** Пауза после ручного вмешательства. */
    const val PAUSE_MS = 15 * 60_000L
    /** Состояние должно не меняться столько, прежде чем по нему решать. */
    const val SETTLE_MS = 5_000L
    /** Сколько ждать, что машина подтвердит наш обдув. */
    const val CONFIRM_MS = 12_000L
    /** Данных не было дольше — всё могло поменяться без нас, начинаем заново. */
    const val GAP_MS = 60_000L

    enum class Phase(val airflow: Airflow, val label: String) {
        WARMUP(Airflow.FOOT, "прогрев"),
        STEADY(Airflow.FACE_FOOT, "ровно"),
        COOLDOWN(Airflow.FACE, "охлаждение")
    }

    /** Почему автоматика сейчас делает или не делает что-то. */
    enum class Status { OFF, NO_DATA, CLIMATE_OFF, NOT_ALLOWED, NATIVE_AUTO, WINDOW, PAUSED, SETTLING, HOLD, LIMIT, KEEP, SWITCH }

    data class Input(
        val enabled: Boolean,
        /** Управление обдувом разрешено владельцем. */
        val allowed: Boolean,
        /** Снимок свежий. */
        val fresh: Boolean,
        val state: ClimateState,
        /** Уставка, которую выбрал человек (без смещения и компенсации). */
        val setpointC: Double?,
        /** Исправленная температура салона; null — надёжной поправки нет, сырое значение сюда не передают. */
        val cabinC: Double?,
        /** Когда при нас включили климат; null — не видели. */
        val powerOnAt: Long? = null,
        /** Наши переключения, старые первыми. */
        val switches: List<Long> = emptyList(),
        val pausedUntil: Long? = null,
        val pauseReason: String = "",
        val settled: Boolean = true,
        val phase: Phase? = null
    )

    /** [target] != null — переключить обдув; null — остаться. */
    data class Decision(val target: Airflow?, val status: Status, val phase: Phase?, val reason: String)

    private fun num(v: Double) = String.format(java.util.Locale.ROOT, "%.1f", v)

    /** Фаза и её причина. По температуре — с гистерезисом от [prev]; без неё — по уставке и времени. */
    fun phase(cabinC: Double?, setpointC: Double, prev: Phase?, sincePowerOnMs: Long?): Pair<Phase, String> {
        if (cabinC != null) {
            val d = cabinC - setpointC
            val p = when {
                d <= -ENTER_C -> Phase.WARMUP
                d >= ENTER_C -> Phase.COOLDOWN
                prev == Phase.WARMUP && d < -EXIT_C -> Phase.WARMUP
                prev == Phase.COOLDOWN && d > EXIT_C -> Phase.COOLDOWN
                else -> Phase.STEADY
            }
            return p to "в салоне ${num(cabinC)}, уставка ${num(setpointC)}"
        }
        val starting = sincePowerOnMs != null && sincePowerOnMs in 0 until START_PHASE_MS
        val base = "температура салона неизвестна, уставка ${num(setpointC)}"
        return when {
            starting && setpointC >= WARM_SETPOINT_C -> Phase.WARMUP to "$base, климат включён недавно"
            starting && setpointC <= COOL_SETPOINT_C -> Phase.COOLDOWN to "$base, климат включён недавно"
            else -> Phase.STEADY to base
        }
    }

    fun decide(i: Input, now: Long): Decision {
        fun stay(s: Status, why: String, p: Phase? = i.phase) = Decision(null, s, p, why)
        val st = i.state
        if (!i.enabled) return stay(Status.OFF, "выключено", null)
        if (!i.fresh) return stay(Status.NO_DATA, "нет свежих данных машины")
        if (st.power == null) return stay(Status.NO_DATA, "нет данных климата")
        if (!st.power) return stay(Status.CLIMATE_OFF, "климат выключен", null)
        if (!i.allowed) return stay(Status.NOT_ALLOWED, "управление климатом не разрешено")
        if (st.auto == null || st.defrost == null) return stay(Status.NO_DATA, "нет данных климата")
        if (st.auto) return stay(Status.NATIVE_AUTO, "включён штатный AUTO")
        if (st.defrost || st.airflow == Airflow.WINDOW || st.airflow == Airflow.FOOT_WINDOW) {
            return stay(Status.WINDOW, "воздух на стекло")
        }
        if (st.airflow == null || i.setpointC == null) return stay(Status.NO_DATA, "нет обдува или уставки")
        if (i.pausedUntil != null && now < i.pausedUntil) return stay(Status.PAUSED, i.pauseReason)
        if (!i.settled) return stay(Status.SETTLING, "состояние меняется")

        val (p, why) = phase(i.cabinC, i.setpointC, i.phase, i.powerOnAt?.let { now - it })
        if (st.airflow == p.airflow) return stay(Status.KEEP, why, p)
        val last = i.switches.lastOrNull()
        if (last != null && now - last < HOLD_MS) return stay(Status.HOLD, "$why; обдув меняли недавно", p)
        if (i.switches.count { now - it < WINDOW_MS } >= MAX_SWITCHES) {
            return stay(Status.LIMIT, "$why; уже $MAX_SWITCHES переключения за час", p)
        }
        return Decision(p.airflow, Status.SWITCH, p, why)
    }
}

/**
 * Память автоматики между снимками: что меняли мы, а что человек. Источник нажатия не важен (карточка, пресет,
 * сценарий, руль, штатный экран): сравниваются два установившихся состояния машины. Не потокобезопасен.
 */
class EvoClimateAutoSession {
    data class Step(val decision: EvoClimateAuto.Decision, val events: List<String>, val pausedUntil: Long?)

    /** То, что меняет человек. */
    private data class Knobs(
        val power: Boolean?, val auto: Boolean?, val defrost: Boolean?,
        val airflow: Airflow?, val fan: Int?, val target: Double?
    )

    private data class Sent(val from: Airflow?, val to: Airflow, val at: Long)

    private var enabled = false
    private var base: Knobs? = null
    private var seen: Knobs? = null
    private var seenAt = 0L
    private var freshAt: Long? = null
    private var powerOnAt: Long? = null
    private var phase: EvoClimateAuto.Phase? = null
    private var switches: List<Long> = emptyList()
    private var pausedUntil: Long? = null
    private var pauseReason = ""
    private var sent: Sent? = null
    private var failures = 0
    private var last: EvoClimateAuto.Decision? = null

    /** Тумблер. Снимает паузу; счётчик переключений остаётся, чтобы тумблером нельзя было обойти лимит. */
    fun setEnabled(on: Boolean) {
        enabled = on
        restart()
        pausedUntil = null
        failures = 0
        last = null
    }

    private fun restart() {
        base = null
        seen = null
        powerOnAt = null
        phase = null
        sent = null
    }

    /** Команда уходит в машину. */
    fun onSend(target: Airflow, now: Long) {
        sent = Sent(base?.airflow, target, now)
        switches = (switches + now).takeLast(EvoClimateAuto.MAX_SWITCHES)
    }

    /** Команда не ушла: ждать подтверждения нечего. */
    fun onSendFailed(now: Long): List<String> {
        sent = null
        return failed(now, "команда не прошла")
    }

    private fun failed(now: Long, why: String): List<String> {
        failures++
        if (failures < 2) return listOf("$why, повтор не раньше чем через ${EvoClimateAuto.HOLD_MS / 60_000} мин")
        failures = 0
        return pause(now, "$why дважды подряд")
    }

    private fun pause(now: Long, why: String): List<String> {
        val was = pausedUntil?.let { now < it } == true
        pausedUntil = now + EvoClimateAuto.PAUSE_MS
        pauseReason = why
        return if (was) emptyList() else listOf("пауза ${EvoClimateAuto.PAUSE_MS / 60_000} мин — $why")
    }

    /** Что сменил человек между установившимися [b] и [k]; пусто — ничего. */
    private fun manual(b: Knobs, k: Knobs): String {
        val what = ArrayList<String>()
        if (b.airflow != null && k.airflow != null && b.airflow != k.airflow) what += "обдув"
        // Из AUTO выходят вентилятором: это не спор с нами, а начало работы.
        if (b.auto != true) {
            if (b.fan != null && k.fan != null && b.fan != k.fan) what += "вентилятор"
            if (b.target != null && k.target != null && abs(b.target - k.target) > 0.25) what += "уставка"
        }
        return what.joinToString(", ")
    }

    fun step(
        state: ClimateState, fresh: Boolean, allowed: Boolean, setpointC: Double?, cabinC: Double?, now: Long
    ): Step {
        val events = ArrayList<String>()
        if (pausedUntil?.let { now >= it } == true) {
            pausedUntil = null
            if (enabled) events += "пауза закончилась"
        }
        var settled = false
        if (enabled && fresh) {
            if (freshAt?.let { now - it > EvoClimateAuto.GAP_MS } == true) restart()
            freshAt = now
            val k = Knobs(state.power, state.auto, state.defrost, state.airflow, state.fan, state.targetTemp)
            if (k != seen) {
                seen = k
                seenAt = now
            }
            settled = now - seenAt >= EvoClimateAuto.SETTLE_MS
            // Питание видно сразу: время фазы считаем от самого включения.
            if (base?.power == false && k.power == true && powerOnAt == null) powerOnAt = now
            if (settled) settled = settle(k, now, events)
        }
        val d = EvoClimateAuto.decide(
            EvoClimateAuto.Input(
                enabled, allowed, fresh, state, setpointC, cabinC, powerOnAt, switches,
                pausedUntil, pauseReason, settled, phase
            ), now
        )
        if (d.phase != null) {
            if (phase != d.phase) events += "фаза «${d.phase.label}» — ${d.reason}"
            phase = d.phase
        }
        if (enabled && d.status != last?.status && d.status in REPORTED) events += "жду — ${d.reason}"
        // «Состояние меняется» не считаем новым состоянием: иначе одно ожидание писалось бы дважды.
        if (d.status != EvoClimateAuto.Status.SETTLING) last = d
        return Step(d, events, pausedUntil)
    }

    /** Установившееся состояние [k]. false — решать ещё рано (ждём подтверждения своей команды). */
    private fun settle(k: Knobs, now: Long, events: MutableList<String>): Boolean {
        val b = base
        if (b == null) {
            base = k
            return true
        }
        if (b.power != k.power) {
            // Питание — новый сеанс: прежняя пауза к нему не относится.
            if (k.power != true) powerOnAt = null
            phase = null
            sent = null
            pausedUntil = null
            failures = 0
            base = k
            return true
        }
        if (k.power != true || k.auto == true || k.defrost == true || b.defrost == true) {
            sent = null
            base = k
            return true
        }
        var from: Knobs = b
        sent?.let { s ->
            when {
                k.airflow == s.to -> {
                    sent = null
                    failures = 0
                    from = b.copy(airflow = s.to)
                }
                k.airflow == s.from && now - s.at < EvoClimateAuto.CONFIRM_MS -> return false
                k.airflow == s.from -> {
                    sent = null
                    events += failed(now, "машина не подтвердила обдув «${s.to.label}»")
                }
                else -> sent = null
            }
        }
        val what = manual(from, k)
        if (what.isNotEmpty()) events += pause(now, "изменено вручную: $what")
        base = k
        return true
    }

    private companion object {
        /** О каких остановках писать в журнал (один раз, при входе). */
        val REPORTED = setOf(
            EvoClimateAuto.Status.NOT_ALLOWED, EvoClimateAuto.Status.NATIVE_AUTO,
            EvoClimateAuto.Status.WINDOW, EvoClimateAuto.Status.LIMIT
        )
    }
}

/** Состояние для карточки. */
data class EvoAutoView(
    val enabled: Boolean = false,
    val status: EvoClimateAuto.Status = EvoClimateAuto.Status.OFF,
    val phase: EvoClimateAuto.Phase? = null,
    val reason: String = "",
    /** Сколько ещё пауза, минут (вверх); 0 — паузы нет. */
    val pauseMin: Int = 0
)
