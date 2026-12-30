package com.evolute.fogbrake

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Очередь записей в мост: всё, что уходит в сокет ADB, выполняется по порядку на одном
 * фоновом потоке.
 *
 * Движок вызывают и с главного потока (переключатель в UI, onStartCommand/onDestroy
 * сервиса). Запись в сокет с главного потока на Android бросает NetworkOnMainThreadException;
 * CarLink её глотал, и при выключении автоматики из UI команда «ПТФ OFF» и возврат режима
 * света молча терялись (а долг по свету при этом считался погашенным).
 */
class SerialWriter(private val name: String) {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, name).apply { isDaemon = true }
    }

    @Volatile
    var closed = false
        private set

    /** Поставить запись в очередь. false — очередь уже закрыта, запись отброшена. */
    @Synchronized
    fun post(task: () -> Unit): Boolean {
        if (closed) return false
        return try {
            executor.execute { runCatching(task) }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    /** Последняя задача: выполнится после всех уже поставленных; дальше очередь закрыта. */
    @Synchronized
    fun close(last: () -> Unit) {
        if (closed) return
        closed = true
        try {
            executor.execute { runCatching(last) }
        } catch (_: RejectedExecutionException) {
        }
        executor.shutdown()
    }
}
