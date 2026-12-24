package com.evolute.evodeck.core.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** docs/SLEEP-FIX.md: когда опрос EvoCar/мост ПТФ обязаны стоять. */
class SleepPolicyTest {

    private fun i(
        screenOn: Boolean = false,
        idle: Boolean = false,
        shutdown: Boolean = false,
        offAt: Long? = 0L,
        speed: Double? = null,
        age: Long? = null,
        now: Long = 0L,
        movedAt: Long? = null
    ) = SleepPolicy.Input(screenOn, idle, shutdown, offAt, speed, age, now, movedAt)

    @Test
    fun screenOnRuns() {
        assertTrue(SleepPolicy.shouldRun(i(screenOn = true, offAt = null)))
    }

    @Test
    fun accOffStopsPollingAfterGrace() {
        // ACC off: экран погас, машина стоит.
        assertTrue(SleepPolicy.shouldRun(i(offAt = 0L, speed = 0.0, age = 100L, now = 1_000L)))
        assertFalse(SleepPolicy.shouldRun(i(offAt = 0L, speed = 0.0, age = 100L, now = SleepPolicy.GRACE_MS)))
        assertFalse(SleepPolicy.shouldRun(i(offAt = 0L, speed = null, now = 60_000L)))
    }

    @Test
    fun unknownScreenOffTimeSleepsImmediately() {
        assertFalse(SleepPolicy.shouldRun(i(offAt = null, now = 0L)))
    }

    @Test
    fun dozeAndShutdownAlwaysSleep() {
        assertFalse(SleepPolicy.shouldRun(i(screenOn = true, idle = true)))
        assertFalse(SleepPolicy.shouldRun(i(screenOn = true, shutdown = true)))
        assertFalse(SleepPolicy.shouldRun(i(idle = true, speed = 80.0, age = 10L)))
    }

    @Test
    fun screenOffWhileDrivingKeepsRunning() {
        val far = SleepPolicy.GRACE_MS * 10
        assertTrue(SleepPolicy.shouldRun(i(offAt = 0L, speed = 60.0, age = 500L, now = far)))
    }

    @Test
    fun staleSpeedDoesNotKeepAwake() {
        val far = SleepPolicy.GRACE_MS * 10
        assertFalse(
            SleepPolicy.shouldRun(
                i(offAt = 0L, speed = 60.0, age = SleepPolicy.SPEED_FRESH_MS + 1, now = far)
            )
        )
        assertFalse(SleepPolicy.shouldRun(i(offAt = 0L, speed = 2.0, age = 10L, now = far)))
    }

    @Test
    fun recheckOnlyWhileGraceOrMoving() {
        assertNull(SleepPolicy.recheckInMs(i(screenOn = true)))
        assertEquals(SleepPolicy.GRACE_MS - 1_000L, SleepPolicy.recheckInMs(i(offAt = 0L, now = 1_000L)))
        // Уже спим — таймер не нужен, будит только SCREEN_ON.
        assertNull(SleepPolicy.recheckInMs(i(offAt = 0L, now = SleepPolicy.GRACE_MS)))
        // Едем с погашенным экраном — проверяем раз в 5 с, пока не остановимся.
        assertEquals(5_000L, SleepPolicy.recheckInMs(i(offAt = 0L, speed = 50.0, age = 10L, now = 100_000L)))
        // Даже сразу после SCREEN_OFF на ходу: иначе остановку заметили бы только через 15 с.
        assertEquals(5_000L, SleepPolicy.recheckInMs(i(offAt = 0L, speed = 50.0, age = 10L, now = 100L)))
    }

    @Test
    fun stopAfterScreenOffWhileDrivingWaitsGraceFromStop() {
        // Экран погашен на ходу давно, последнее движение — 3 с назад (светофор).
        val stop = i(offAt = 0L, speed = 0.0, age = 100L, now = 303_000L, movedAt = 300_000L)
        assertTrue("стоянка 3 с < 15 с — не спим", SleepPolicy.shouldRun(stop))
        assertEquals(12_000L, SleepPolicy.recheckInMs(stop))
        val long = i(offAt = 0L, speed = 0.0, age = 100L, now = 300_000L + SleepPolicy.GRACE_MS, movedAt = 300_000L)
        assertFalse("стоим 15 с — спим", SleepPolicy.shouldRun(long))
        assertNull(SleepPolicy.recheckInMs(long))
    }

    @Test
    fun accOffAfterDrivingStillCountsFromScreenOff() {
        // Ехали с включённым экраном, ACC off через 5 с после остановки: отсчёт от SCREEN_OFF.
        assertTrue(SleepPolicy.shouldRun(i(offAt = 100_000L, speed = 0.0, age = 50L, now = 114_000L, movedAt = 95_000L)))
        assertFalse(SleepPolicy.shouldRun(i(offAt = 100_000L, speed = 0.0, age = 50L, now = 115_000L, movedAt = 95_000L)))
    }

    @Test
    fun stopBetweenRechecksCountsFromFirstStillRecheck() {
        // Пересчёт на ходу (экран погашен давно) видит движение: отметка — время отсчёта.
        val driving = i(offAt = 0L, speed = 50.0, age = 100L, now = 100_000L)
        val m1 = SleepPolicy.lastMovingAfter(driving, wasMoving = false)
        assertEquals(99_900L, m1)
        // Следующий пересчёт через 5 с видит стоянку; когда именно встали — неизвестно,
        // поэтому стоянку считаем отсюда, а не от прошлого движения (иначе сон через 10 с).
        val still = i(offAt = 0L, speed = 0.0, age = 100L, now = 105_000L, movedAt = m1)
        val m2 = SleepPolicy.lastMovingAfter(still, wasMoving = true)
        assertEquals(105_000L, m2)
        val stillMarked = still.copy(lastMovingAtMs = m2)
        assertTrue(SleepPolicy.shouldRun(stillMarked))
        assertEquals(SleepPolicy.GRACE_MS, SleepPolicy.recheckInMs(stillMarked))
        // Стоим дальше: отметка не двигается, сон ровно через GRACE_MS.
        val later = i(offAt = 0L, speed = 0.0, age = 100L, now = 105_000L + SleepPolicy.GRACE_MS, movedAt = m2)
        assertEquals(m2, SleepPolicy.lastMovingAfter(later, wasMoving = false))
        assertFalse(SleepPolicy.shouldRun(later))
        // Не ехали и не видели движения — отметки нет.
        assertNull(SleepPolicy.lastMovingAfter(i(offAt = 0L, speed = 0.0, age = 100L, now = 5_000L), false))
    }

    @Test
    fun movingSampleTimeIsSampleNotNow() {
        assertEquals(9_500L, SleepPolicy.movingSampleAtMs(i(speed = 40.0, age = 500L, now = 10_000L)))
        assertNull(SleepPolicy.movingSampleAtMs(i(speed = 2.0, age = 500L, now = 10_000L)))
        assertNull(SleepPolicy.movingSampleAtMs(i(speed = 40.0, age = SleepPolicy.SPEED_FRESH_MS + 1, now = 60_000L)))
    }
}
