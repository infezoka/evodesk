package com.evolute.fogbrake

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SerialWriterTest {

    @Test
    fun tasksRunInOrder_offTheCallerThread_andCloseRunsLast() {
        val w = SerialWriter("test-writer")
        val caller = Thread.currentThread()
        val log = Collections.synchronizedList(mutableListOf<String>())
        val threads = Collections.synchronizedSet(mutableSetOf<Thread>())
        val done = CountDownLatch(1)
        repeat(50) { i ->
            assertTrue(w.post {
                threads += Thread.currentThread()
                log += "set:$i"
            })
        }
        w.close {
            log += "quit"
            done.countDown()
        }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals((0 until 50).map { "set:$it" } + "quit", log.toList())
        assertEquals(1, threads.size)
        assertNotEquals(caller, threads.first())
    }

    @Test
    fun afterClose_tasksAreDropped_andFailuresDoNotStopQueue() {
        val w = SerialWriter("test-writer")
        val log = Collections.synchronizedList(mutableListOf<String>())
        val done = CountDownLatch(1)
        w.post { throw IllegalStateException("socket") } // ошибка записи не убивает очередь
        w.post { log += "off" }
        w.close {
            log += "quit"
            done.countDown()
        }
        assertFalse(w.post { log += "late" })
        w.close { log += "second close" }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(listOf("off", "quit"), log.toList())
        assertTrue(w.closed)
    }
}
