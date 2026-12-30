package com.evolute.fogbrake.engine

import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionLogTest {

    @Test
    fun keepsLastLimitLines_andClears() {
        var now = 0L
        val log = DecisionLog(3) { now }
        repeat(5) { i ->
            now = i * 1_000L
            log.add("line $i")
        }
        val lines = log.recent()
        assertEquals(3, lines.size)
        assertTrue(lines[0].endsWith(" line 2"))
        assertTrue(lines[2].endsWith(" line 4"))
        log.clear()
        assertTrue(log.recent().isEmpty())
    }

    @Test
    fun concurrentWriters_getTheirOwnTimestamps() {
        // У каждого потока «время»: общий SimpleDateFormat без замка мог отдать чужое.
        val time = ThreadLocal<Long>()
        val log = DecisionLog(100_000) { time.get() }
        val errors = Collections.synchronizedList(mutableListOf<String>())
        val threads = (0 until 8).map { n ->
            Thread {
                val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
                repeat(2_000) { i ->
                    val t = (n * 7_919L + i * 3_607L) * 1_000L
                    time.set(t)
                    try {
                        val got = log.add("t$n-$i")
                        val want = "${fmt.format(Date(t))} t$n-$i"
                        if (got != want) errors += "$got != $want"
                    } catch (e: Throwable) {
                        errors += e.toString()
                    }
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(errors.take(3).joinToString(), errors.isEmpty())
        assertEquals(16_000, log.recent().size)
    }
}
