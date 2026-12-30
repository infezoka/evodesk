package com.evolute.evodeck.core.power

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
 *  - экран выключен и машина стоит/скорость неизвестна → спать через [GRACE_MS]
 *    стоянки: отсчёт от позднего из SCREEN_OFF и последнего движения.
 */
object SleepPolicy {
    const val GRACE_MS = 15_000L
    const val MOVING_KMH = 3.0
    const val SPEED_FRESH_MS = 10_000L

    /** Едем с погашенным экраном: как часто проверять, не остановились ли. */
    const val MOVING_RECHECK_MS = 5_000L

    data class Input(
        val screenOn: Boolean,
        val deviceIdle: Boolean = false,
        val shuttingDown: Boolean = false,
        /** elapsedRealtime момента SCREEN_OFF; null — неизвестно (считаем «давно»). */
        val screenOffAtMs: Long? = null,
        val speedKmh: Double? = null,
        /** Возраст последней скорости, мс; null — скорости не было. */
        val speedAgeMs: Long? = null,
        val nowMs: Long = 0L,
        /**
         * elapsedRealtime, с которого стоим по данным скорости: последний отсчёт «едем» или
         * первый пересчёт, заметивший остановку ([lastMovingAfter]); null — движения не видели.
         * Ведёт PowerGate.
         */
        val lastMovingAtMs: Long? = null
    )

    /** Свежая скорость выше [MOVING_KMH]. */
    fun moving(i: Input): Boolean {
        val speed = i.speedKmh ?: return false
        val age = i.speedAgeMs ?: return false
        return age in 0..SPEED_FRESH_MS && speed > MOVING_KMH
    }

    /** Момент отсчёта скорости, по которому видно движение; null — сейчас не едем. */
    fun movingSampleAtMs(i: Input): Long? = if (moving(i)) i.nowMs - (i.speedAgeMs ?: 0L) else null

    /**
     * Новое значение [Input.lastMovingAtMs] после пересчёта [i]. [wasMoving] — ехали ли на
     * прошлом пересчёте. На ходу пересчёт раз в [MOVING_RECHECK_MS], момент остановки между
     * ними не виден: чтобы стоянка не вышла короче [GRACE_MS], её началом считаем пересчёт,
     * первым заметивший остановку.
     */
    fun lastMovingAfter(i: Input, wasMoving: Boolean): Long? {
        val mark = movingSampleAtMs(i) ?: i.nowMs.takeIf { wasMoving } ?: return i.lastMovingAtMs
        val prev = i.lastMovingAtMs
        return if (prev == null || mark > prev) mark else prev
    }

    /**
     * С какого момента стоим с погашенным экраном: позднее из SCREEN_OFF и последнего движения.
     * Раньше отсчёт шёл только от SCREEN_OFF, и после «погасил экран на ходу» первая же
     * остановка (светофор) усыпляла ПТФ/стопы за ≤ 5 с, а не за [GRACE_MS] (docs/SLEEP-FIX.md).
     */
    private fun stillSinceMs(i: Input): Long? {
        val off = i.screenOffAtMs
        val moved = i.lastMovingAtMs
        return when {
            off == null -> moved
            moved == null -> off
            else -> maxOf(off, moved)
        }
    }

    fun shouldRun(i: Input): Boolean {
        if (i.shuttingDown || i.deviceIdle) return false
        if (i.screenOn) return true
        if (moving(i)) return true
        val since = stillSinceMs(i) ?: return false
        return i.nowMs - since < GRACE_MS
    }

    /** Через сколько мс имеет смысл пересчитать решение (пока экран выключен и мы ещё бодрствуем). */
    fun recheckInMs(i: Input): Long? {
        if (i.screenOn || i.shuttingDown || i.deviceIdle) return null
        if (!shouldRun(i)) return null
        // Едем с погашенным экраном — проверяем раз в 5 с, пока не остановимся.
        if (moving(i)) return MOVING_RECHECK_MS
        val since = stillSinceMs(i) ?: return GRACE_MS
        val left = GRACE_MS - (i.nowMs - since)
        return if (left > 0) left.coerceAtLeast(250L) else MOVING_RECHECK_MS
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
