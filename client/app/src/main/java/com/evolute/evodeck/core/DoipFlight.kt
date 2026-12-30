package com.evolute.evodeck.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Одна DoIP-рутина на процесс. При старте без ADB `ensureAdb` зовут сразу несколько потоков, и параллельные сессии
 * запрашивали бы у ECU seed одновременно. Кто пришёл во время рутины, ждёт и берёт её итог, а не запускает свою.
 */
internal class DoipFlight {

    /** [cut] — рутину оборвал срок вызвавшего (загрузка): ждавшему с большим сроком такой итог не годится. */
    data class Result(val ok: Boolean, val summary: String, val cut: Boolean = false)

    private val lock = ReentrantLock()
    @Volatile private var runs = 0
    @Volatile private var last: Result? = null

    fun run(deadline: Deadline, routine: () -> Result): Result {
        val seen = runs
        if (!lock.tryLock(deadline.cap(MAX_WAIT_MS), TimeUnit.MILLISECONDS)) {
            return Result(false, "идёт в другом потоке, не дождались", cut = true)
        }
        try {
            last?.let { if (runs != seen && (!it.cut || deadline.expired)) return it }
            return routine().also {
                last = it
                runs++
            }
        } finally {
            lock.unlock()
        }
    }

    companion object {
        const val MAX_WAIT_MS = 30_000L
        val process = DoipFlight()
    }
}
