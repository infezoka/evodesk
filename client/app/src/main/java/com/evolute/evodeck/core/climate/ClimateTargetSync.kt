package com.evolute.evodeck.core.climate

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Уставка на карточке климата: оптимистичный показ, сбор быстрых шагов −/+
 * в одну команду (debounce) и гистерезис значения от машины.
 *
 * Чистая логика без Android и корутин: время передаётся явно, отправкой
 * управляет UI-воркер по [waitMs]/[takeDue]/[onSendResult].
 *
 * - [step] сразу меняет показ ([shown]) и откладывает отправку на [debounceMs];
 *   новые шаги в окне сдвигают отправку, уходит только последнее значение.
 * - Пока команда в пути, новые шаги копятся и уходят следующей командой
 *   (не раньше [minIntervalMs] после предыдущей).
 * - Значение от машины ([onReadback]) идёт через [TempHysteresis] с настраиваемой
 *   мёртвой зоной [deadbandC] ([ClimateTuning.deadbandC]): джиттер меньше
 *   [deadbandC] не двигает цифру. Если оно в пределах [confirmToleranceC]
 *   (min(мёртвая зона, полшага 0,25 °C)) от ожидаемого — ожидание не перетирается
 *   (а после отправки считается подтверждённым). До отправки шага ([takeDue])
 *   readback ничего не подтверждает: это состояние машины до нажатия.
 *   Шаг, сделанный во время отправки, переживает [onSendResult] и уходит следующей командой.
 *   Пришедший **до** [onSendResult] readback тоже закрывает ожидание: поток EvoCar
 *   обгоняет ответ демона, который ждёт 1-секундного удержания клавиши.
 * - Без подтверждения ожидание снимается через [confirmTimeoutMs] после отправки,
 *   причина пишется в [expiredReason] (для журнала), показ возвращается к машине.
 * - [bind] со сменой ключа (профиль, карточка) сбрасывает всё, чтобы не залипало.
 */
class ClimateTargetSync(
    val debounceMs: Long = DEBOUNCE_MS,
    val deadbandC: Double = DEADBAND_C,
    private val confirmTimeoutMs: Long = CONFIRM_TIMEOUT_MS,
    private val minIntervalMs: Long = ClimateLimits.MIN_INTERVAL_MS + 100L
) {
    private val hysteresis = TempHysteresis(deadbandC)
    private var readback: Double? = null
    private var lastStepAt = 0L
    private var sentAt = 0L
    private var unsent = false
    private var key: Any? = null

    /** Ожидаемая уставка (после нажатий), пока машина её не подтвердила. */
    var expected: Double? = null
        private set

    /** Команда уставки сейчас выполняется. */
    var inFlight: Boolean = false
        private set

    /** Показ ещё не подтверждён машиной (цифру можно приглушить). */
    val pending: Boolean get() = expected != null

    /** Что показывать: ожидание или значение машины после гистерезиса. */
    val shown: Double? get() = expected ?: readback

    /**
     * Причина последнего снятия ожидания по таймауту — для журнала и подписи.
     * null — ожидание не снималось (или снималось успехом/сбросом).
     */
    var expiredReason: String? = null
        private set

    /** Привязка к карточке/профилю: смена ключа сбрасывает состояние. */
    fun bind(newKey: Any?): Boolean {
        if (newKey == key) return false
        key = newKey
        reset()
        return true
    }

    fun reset() {
        hysteresis.reset()
        readback = null
        lastRaw = null
        expected = null
        unsent = false
        inFlight = false
        lastStepAt = 0L
        sentAt = 0L
        expiredReason = null
    }

    /**
     * Допуск подтверждения: не шире мёртвой зоны и строго меньше полушага сетки
     * (0,25 °C). Иначе при мёртвой зоне 1,0 °C и шаге 0,5 соседняя (старая)
     * уставка машины «подтверждала» бы новое ожидание.
     */
    val confirmToleranceC: Double = min(deadbandC, ClimateLimits.TEMP_STEP / 2)

    /** Последнее сырое (без гистерезиса) значение от машины — для подтверждения. */
    private var lastRaw: Double? = null

    /** Новое значение уставки от машины. */
    fun onReadback(value: Double?, now: Long) {
        lastRaw = value
        val exp = expected
        if (exp != null && unsent && !inFlight) {
            // Шаг ещё не отправлен: readback — состояние до нажатия, подтверждать
            // им нечего. Показ остаётся ожиданием, readback просто обновляется.
            readback = hysteresis.update(value)
            return
        }
        if (exp != null && value != null && abs(value - exp) < confirmToleranceC) {
            // Машина пришла к ожидаемому (или джиттер вокруг него): ожидание не перетираем.
            readback = hysteresis.seed(exp)
            expiredReason = null
            if (!unsent && !inFlight) expected = null
            return
        }
        readback = hysteresis.update(value)
        expire(now)
    }

    /** Шаг −/+: показать сразу, отправить позже последним значением. */
    fun step(next: Double, now: Long) {
        expected = next
        lastStepAt = now
        unsent = true
        expiredReason = null
    }

    /** Через сколько мс пора отправлять; null — нечего отправлять (или ждём текущую команду). */
    fun waitMs(now: Long): Long? {
        if (!unsent || inFlight) return null
        val due = max(lastStepAt + debounceMs, if (sentAt == 0L) 0L else sentAt + minIntervalMs)
        return (due - now).coerceAtLeast(0L)
    }

    /** Значение к отправке, если срок подошёл; помечает команду «в пути». */
    fun takeDue(now: Long): Double? {
        val wait = waitMs(now) ?: return null
        if (wait > 0L) return null
        val v = expected ?: run { unsent = false; return null }
        unsent = false
        inFlight = true
        return v
    }

    /** Уставку шлёт кто-то другой (пресет): показать ожидание, не дублировать отправку. */
    fun markSending(value: Double) {
        expected = value
        unsent = false
        inFlight = true
    }

    /**
     * Итог отправки. Неуспех без новых шагов снимает ожидание (показ — машина).
     * true — пока команда была в пути, появился новый неотправленный шаг:
     * вызывающий обязан разбудить воркер отправки.
     */
    fun onSendResult(ok: Boolean, now: Long): Boolean {
        inFlight = false
        sentAt = now
        if (unsent) {
            // Пока команда была в пути, пользователь нажал ещё: ожидание — уже новое
            // значение, его нельзя ни подтверждать старым readback, ни снимать, иначе
            // takeDue увидит expected == null и шаг потеряется.
            return true
        }
        if (ok) {
            // Readback из потока EvoCar может прийти **раньше** ответа демона (тот
            // отвечает только после 1-секундного удержания клавиши). Раньше такое
            // ожидание оставалось висеть до таймаута и попадало в журнал как
            // «не подтверждена», хотя машина уже была на месте, — «гистерезис не
            // работает». Поэтому успех команды закрывает ожидание, если машина уже
            // в мёртвой зоне от него.
            confirmFromReadback()
        } else {
            expected = null
        }
        return false
    }

    /**
     * Снять ожидание, если последнее значение машины уже в [deadbandC] от него.
     * true — ожидание снято. Используется и при readback, и после успешной отправки.
     */
    private fun confirmFromReadback(): Boolean {
        val exp = expected ?: return false
        val rb = lastRaw ?: return false
        if (abs(rb - exp) >= confirmToleranceC) return false
        readback = hysteresis.seed(exp)
        expected = null
        expiredReason = null
        return true
    }

    /** Снять ожидание, если машина так и не подтвердила. true — показ изменился. */
    fun expire(now: Long): Boolean {
        if (expected == null || unsent || inFlight || sentAt == 0L) return false
        if (now - sentAt < confirmTimeoutMs) return false
        val target = expected
        expected = null
        expiredReason = buildString {
            append("уставка ").append(ClimateMath.label(target))
            append(" не подтверждена за ").append(confirmTimeoutMs / 1000.0).append(" с")
            append(" (мёртвая зона ").append(deadbandC).append(" °C)")
            readback?.let { append("; показываю ").append(ClimateMath.label(it)) }
        }
        return true
    }

    companion object {
        const val DEBOUNCE_MS = 400L

        /** Ширина мёртвой зоны по умолчанию; карточка передаёт значение из [ClimateTuning]. */
        const val DEADBAND_C = 0.5
        const val CONFIRM_TIMEOUT_MS = 5_000L
    }
}
