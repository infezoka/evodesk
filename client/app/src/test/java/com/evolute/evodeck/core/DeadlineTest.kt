package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Общий срок BootReceiver и ожидание adbd после DoIP — на подменённых часах, без пауз. */
class DeadlineTest {

    private var now = 1_000L
    private val sleeps = ArrayList<Long>()
    private fun deadline(ms: Long) = Deadline.after(ms, clock = { now }, sleeper = { sleeps += it; now += it })

    @Test
    fun `boot budget leaves room under the 60 second broadcast limit`() {
        assertTrue(Deadline.BOOT_BUDGET_MS + AdbShell.SHELL_TIMEOUT_MS < 60_000L)
        assertTrue(AdbShell.DOIP_BUDGET_MS < Deadline.BOOT_BUDGET_MS)
        assertTrue(AdbWait.AFTER_DOIP_MS < Deadline.BOOT_BUDGET_MS)
    }

    @Test
    fun `timeouts are capped by the remaining time`() {
        val d = deadline(10_000L)
        assertEquals(8_000L, d.cap(8_000L))
        now += 7_000L
        assertEquals(3_000L, d.cap(8_000L))
        now += 5_000L
        assertTrue(d.expired)
        assertEquals(0L, d.cap(8_000L))
        assertFalse(Deadline.NONE.expired)
        assertTrue(Deadline.NONE.unlimited)
        assertFalse(d.unlimited)
        assertEquals(8_000L, Deadline.NONE.cap(8_000L))
    }

    @Test
    fun `sub deadline never outlives the parent`() {
        val d = deadline(10_000L)
        assertEquals(5_000L, d.within(5_000L).remainingMs())
        assertEquals(10_000L, d.within(60_000L).remainingMs())
        // Deadline.NONE живёт по реальным монотонным часам: между within() и
        // remainingMs() может пройти миллисекунда-другая, точное равенство нестабильно.
        assertTrue(Deadline.NONE.within(15_000L).remainingMs() in 14_000L..15_000L)
    }

    @Test
    fun `pause is cut by the deadline`() {
        val d = deadline(1_000L)
        assertTrue(d.pause(400L))
        assertFalse(d.pause(5_000L))
        assertEquals(listOf(400L, 600L), sleeps)
    }

    @Test
    fun `interrupted pause restores the interrupt flag`() {
        val d = Deadline.after(
            10_000L,
            clock = { now },
            sleeper = { throw InterruptedException("остановка") }
        )
        assertTrue(d.pause(1_000L))
        // Thread.interrupted() возвращает и сбрасывает флаг: проверяем, что он был восстановлен.
        assertTrue("флаг прерывания потерян", Thread.interrupted())
    }

    @Test
    fun `adbd is awaited with pauses until it answers`() {
        var tries = 0
        val (session, why) = AdbWait.await(deadline(15_000L), pauseMs = 1_500L) {
            tries++
            if (tries < 3) AdbCheck.Down("connection refused") else AdbCheck.Up("adb", "1")
        }
        assertEquals("adb", session)
        assertEquals("", why)
        assertEquals(3, tries)
        assertEquals(listOf(1_500L, 1_500L), sleeps)
    }

    @Test
    fun `waiting for adbd gives up at the deadline with the last reason`() {
        var tries = 0
        val (session, why) = AdbWait.await(deadline(4_000L), pauseMs = 1_500L) {
            tries++
            AdbCheck.Down("connection refused")
        }
        assertNull(session)
        assertEquals(3, tries)
        assertTrue(why, why.contains("connection refused"))
        assertTrue(why, why.contains("попыток: 3"))
    }

    @Test
    fun `log tells a dead adbd from a disabled one`() {
        val down = AdbWait.describe(AdbCheck.Down("refused"))
        val disabled = AdbWait.describe(AdbCheck.Up(Unit, "0"))
        assertTrue(down, down.contains("не отвечает (refused)"))
        assertFalse(down, down.contains("adb_enabled"))
        assertTrue(disabled, disabled.contains("adbd отвечает, но adb_enabled=0"))
    }
}
