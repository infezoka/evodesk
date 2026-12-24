package com.evolute.sleepfix

/**
 * Общий срок на цепочку действий. BootReceiver живёт под лимитом фонового broadcast
 * (60 с до ANR), поэтому все паузы, DoIP, повторы подключения и shell-команды считаются
 * от одного срока [BOOT_BUDGET_MS], а не каждый с отдельным таймаутом.
 *
 * Часы монотонные (`System.nanoTime`), их можно подменить в тестах вместе с паузой.
 */
class Deadline private constructor(
    /** Момент окончания по [clock]; [Long.MAX_VALUE] — без срока. */
    private val endMs: Long,
    private val clock: () -> Long,
    private val sleeper: (Long) -> Unit
) {

    /** Сколько осталось, мс; [Long.MAX_VALUE] — без срока. */
    fun remainingMs(): Long =
        if (endMs == Long.MAX_VALUE) Long.MAX_VALUE else (endMs - clock()).coerceAtLeast(0L)

    val expired: Boolean get() = remainingMs() <= 0L

    /** Таймаут шага, но не дальше общего срока. */
    fun cap(ms: Long): Long = minOf(ms, remainingMs())

    /** Более короткий срок внутри этого: подшаг не съест весь общий бюджет. */
    fun within(ms: Long): Deadline {
        val now = clock()
        val sub = if (ms >= Long.MAX_VALUE - now) Long.MAX_VALUE else now + ms
        return Deadline(minOf(endMs, sub), clock, sleeper)
    }

    /** Пауза, обрезанная по сроку. false — срок вышел. */
    fun pause(ms: Long): Boolean {
        val d = cap(ms)
        if (d > 0L) runCatching { sleeper(d) }
        return !expired
    }

    /**
     * Повторять [attempt], пока он не вернёт значение или не выйдет срок. Между попытками —
     * пауза [pauseMs]. Попытка не начинается, если срок уже вышел.
     */
    fun <T : Any> retry(pauseMs: Long, attempt: () -> T?): T? {
        while (!expired) {
            attempt()?.let { return it }
            if (!pause(pauseMs)) return null
        }
        return null
    }

    companion object {
        /** Бюджет BootReceiver: запас 15 с до лимита 60 с на одну зависшую shell-команду. */
        const val BOOT_BUDGET_MS = 45_000L

        private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L }
        private val threadSleep: (Long) -> Unit = { Thread.sleep(it) }

        /** Без срока: экран приложения не ограничен лимитом broadcast. */
        val NONE: Deadline = Deadline(Long.MAX_VALUE, monotonicMs, threadSleep)

        fun after(ms: Long, clock: () -> Long = monotonicMs, sleeper: (Long) -> Unit = threadSleep): Deadline =
            Deadline(clock() + ms, clock, sleeper)
    }
}

/** Срок вышел: шаг не выполнялся. Отдельный тип, чтобы журнал не путал это с ошибкой связи. */
class OutOfTimeException(step: String) : java.io.IOException("не успели за отведённое время: $step")
