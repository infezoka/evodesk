package com.evolute.fogbrake.power

/**
 * Когда фоновым циклам (поток EvoCar, мост ПТФ, тикеры) разрешено работать.
 *
 * Цель — не мешать ГУ засыпать после ACC off (docs/SLEEP-FIX.md). Явного сигнала
 * ACC нам не дают, поэтому используем то, что Android присылает всегда:
 * экран выключен / doze / shutdown. Чистая функция, покрыта unit-тестом.
 *
 * Правила:
 *  - shutdown или doze → спать сразу;
 *  - экран включён → работать;
 *  - экран выключен, но машина свежо едет (> [MOVING_KMH]) → работать
 *    (водитель погасил дисплей на ходу — защитные функции не выключаем);
 *  - экран выключен и машина стоит/скорость неизвестна → спать через [GRACE_MS].
 */
object SleepPolicy {
    const val GRACE_MS = 15_000L
    const val MOVING_KMH = 3.0
    const val SPEED_FRESH_MS = 10_000L

    data class Input(
        val screenOn: Boolean,
        val deviceIdle: Boolean = false,
        val shuttingDown: Boolean = false,
        /** elapsedRealtime момента SCREEN_OFF; null — неизвестно (считаем «давно»). */
        val screenOffAtMs: Long? = null,
        val speedKmh: Double? = null,
        /** Возраст последней скорости, мс; null — скорости не было. */
        val speedAgeMs: Long? = null,
        val nowMs: Long = 0L
    )

    fun shouldRun(i: Input): Boolean {
        if (i.shuttingDown || i.deviceIdle) return false
        if (i.screenOn) return true
        val speed = i.speedKmh
        val fresh = i.speedAgeMs != null && i.speedAgeMs in 0..SPEED_FRESH_MS
        if (speed != null && fresh && speed > MOVING_KMH) return true
        val off = i.screenOffAtMs ?: return false
        return i.nowMs - off < GRACE_MS
    }

    /** Через сколько мс имеет смысл пересчитать решение (пока экран выключен и мы ещё бодрствуем). */
    fun recheckInMs(i: Input): Long? {
        if (i.screenOn || i.shuttingDown || i.deviceIdle) return null
        if (!shouldRun(i)) return null
        val off = i.screenOffAtMs ?: return GRACE_MS
        val left = GRACE_MS - (i.nowMs - off)
        return if (left > 0) left.coerceAtLeast(250L) else 5_000L
    }
}

/**
 * Экспоненциальная пауза перед переподключением с потолком.
 * [next] возвращает текущую паузу и удваивает следующую, [reset] — после
 * долгой успешной сессии. Не потокобезопасен.
 */
class Backoff(
    private val initialMs: Long,
    private val maxMs: Long,
    private val factor: Double = 2.0
) {
    init {
        require(initialMs > 0 && maxMs >= initialMs && factor >= 1.0)
    }

    var current: Long = initialMs
        private set

    /** Сколько раз подряд взяли паузу без [reset]. */
    var attempts: Int = 0
        private set

    fun next(): Long {
        val d = current
        attempts++
        current = (current * factor).toLong().coerceIn(initialMs, maxMs)
        return d
    }

    fun reset() {
        current = initialMs
        attempts = 0
    }
}
