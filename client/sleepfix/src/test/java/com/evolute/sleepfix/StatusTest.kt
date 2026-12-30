package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusTest {

    @Test
    fun `fix works only with adb and no job in the queue`() {
        assertTrue(Status(adbOk = true, job = FstrimFix.JobState.CANCELLED).healthy)
        assertFalse(Status(adbOk = true, job = FstrimFix.JobState.SCHEDULED).healthy)
        assertFalse(Status(adbOk = true, job = FstrimFix.JobState.RUNNING).healthy)
        assertFalse(Status(adbOk = true, job = FstrimFix.JobState.UNKNOWN).healthy)
        assertFalse(Status(adbOk = false, job = FstrimFix.JobState.CANCELLED).healthy)
    }

    @Test
    fun `status without the device knows nothing about the trim`() {
        val st = Status(adbOk = false, adbError = "нет ADB")
        assertFalse(st.trimPending)
        assertNull(st.trimAgeSec())
        assertEquals("нет ADB", st.adbError)
    }

    @Test
    fun `status shows the pending trim and the age of the last one`() {
        val probe = FstrimFix.parseProbe(
            "boot=b\nuptime=100.0 1.0\nnow=1000\nstamp=400\nlockboot=b\nlockuntil=1515\nlockstart=615"
        )
        val st = Status(adbOk = true, job = FstrimFix.JobState.CANCELLED, probe = probe)
        assertTrue(st.trimPending)
        assertEquals(600L, st.trimAgeSec())
    }
}
