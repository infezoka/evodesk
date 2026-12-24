package com.evolute.fogbrake.power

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
        now: Long = 0L
    ) = SleepPolicy.Input(screenOn, idle, shutdown, offAt, speed, age, now)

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
    }
}
