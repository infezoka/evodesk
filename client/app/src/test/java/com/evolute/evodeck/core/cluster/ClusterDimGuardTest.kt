package com.evolute.evodeck.core.cluster

import com.evolute.evodeck.core.cluster.ClusterDimGuard.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Возврат яркости приборки после смены режима езды. */
class ClusterDimGuardTest {

    /** Модель машины: смена режима сбрасывает яркость, запись её меняет. */
    private class Car(var mode: String = "3/3/1", var bright: Int? = 25, var target: Int = 25) {
        val guard = ClusterDimGuard()
        val log = ArrayList<Action>()
        var accepts = true
        var now = 100_000L

        fun run(ms: Long, step: Long = 500) {
            val end = now + ms
            while (now < end) {
                now += step
                val a = guard.tick(now, mode, bright, target)
                if (a != Action.None) log += a
                if (a is Action.Apply && accepts) bright = a.target
                if (a is Action.Adopt) target = a.value
            }
        }

        fun applies() = log.filterIsInstance<Action.Apply>()
    }

    @Test
    fun quietWhileNothingChanges() {
        val c = Car()
        c.run(60_000)
        assertTrue(c.log.isEmpty())
    }

    @Test
    fun oneWriteAfterModeChange() {
        val c = Car()
        c.run(10_000)
        val at = c.now
        c.mode = "1/1/1"; c.bright = 100
        c.run(1_500)
        assertTrue("во время анимации не пишем", c.applies().isEmpty())
        assertTrue(c.guard.pending)
        c.run(60_000)
        assertEquals(listOf(Action.Apply(25, nudge = false, attempt = 1, before = 100)), c.applies())
        assertEquals(Action.Done(25, 1), c.log.last())
        assertEquals(25, c.bright)
        assertTrue(c.now > at)
    }

    @Test
    fun repeatedSwitchingRestartsWaiting() {
        val c = Car()
        c.run(10_000)
        for (m in listOf("2/2/1", "1/1/1", "3/3/1", "2/2/1")) {
            c.mode = m; c.bright = 100
            c.run(1_000)
        }
        assertTrue(c.applies().isEmpty())
        c.run(30_000)
        assertEquals(1, c.applies().size)
        assertEquals(25, c.bright)
    }

    @Test
    fun sameReadingStillRewrittenWithNudge() {
        // Читается 25, но приборка могла стать яркой: переписываем через соседнее значение.
        val c = Car()
        c.run(10_000)
        c.mode = "1/1/1"
        c.run(30_000)
        assertEquals(listOf(Action.Apply(25, nudge = true, attempt = 1, before = 25)), c.applies())
    }

    @Test
    fun stopsAfterTwoRefusalsAndKeepsTarget() {
        val c = Car()
        c.run(10_000)
        c.accepts = false
        c.mode = "1/1/1"; c.bright = 100
        c.run(120_000)
        assertEquals(2, c.applies().size)
        assertEquals(Action.GiveUp(25, 100), c.log.last())
        assertEquals("сброс не становится целью", 25, c.target)
        // Следующая смена режима — новая попытка.
        c.accepts = true
        c.mode = "2/2/1"
        c.run(30_000)
        assertEquals(25, c.bright)
    }

    @Test
    fun manualChangeBecomesTarget() {
        val c = Car()
        c.run(10_000)
        c.bright = 70
        c.run(3_000)
        assertTrue("сразу не решаем: смена режима могла прочитаться позже", c.log.isEmpty())
        c.run(30_000)
        assertEquals(listOf<Action>(Action.Adopt(25, 70)), c.log)
        c.mode = "1/1/1"; c.bright = 100
        c.run(30_000)
        assertEquals("возвращается ручной выбор", 70, c.bright)
    }

    @Test
    fun brightnessResetSeenBeforeModeIsNotManual() {
        val c = Car()
        c.run(10_000)
        c.bright = 100
        c.run(3_000)
        c.mode = "1/1/1"
        c.run(30_000)
        assertTrue(c.log.none { it is Action.Adopt })
        assertEquals(25, c.bright)
    }

    @Test
    fun choiceInEvoDeckDuringWaitWins() {
        val c = Car()
        c.run(10_000)
        c.mode = "1/1/1"; c.bright = 100
        c.run(1_000)
        c.target = 50
        c.run(30_000)
        assertEquals(50, c.bright)
        assertEquals(1, c.applies().size)
    }

    @Test
    fun staleReadAfterOwnWriteIsNotManual() {
        // Адаптер ещё отдаёт старое значение после выбора в EvoDeck.
        val c = Car()
        c.run(10_000)
        c.target = 10
        c.run(4_000)
        c.bright = 10
        c.run(30_000)
        assertTrue(c.log.isEmpty())
    }

    @Test
    fun signatureIgnoresEmptyReads() {
        assertNull(ClusterDimGuard.signature(null, listOf(null, "", null)))
        assertEquals("3/?/1", ClusterDimGuard.signature(null, listOf("3", null, "1")))
        assertEquals("3/3/1", ClusterDimGuard.signature("3/3/1", listOf(null, " ", "1")))
        assertEquals("1/3/1", ClusterDimGuard.signature("3/3/1", listOf("1", null, "1")))
        assertTrue(ClusterDimGuard.sameMode("3/?/1", "3/2/1"))
        assertFalse(ClusterDimGuard.sameMode("3/2/1", "1/2/1"))
    }
}
