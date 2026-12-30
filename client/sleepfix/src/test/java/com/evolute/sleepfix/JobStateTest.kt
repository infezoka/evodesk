package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Состояние задания 808 по ответу `get-job-state`. Точный формат вывода на машине в
 * репозиторий не записан, поэтому известные формулировки — из AOSP 11 и
 * `docs/INSTALL-UNINSTALL.md`, а всё нераспознанное честно остаётся UNKNOWN.
 */
class JobStateTest {

    private fun state(output: String) = FstrimFix.parseJobState(output)

    @Test
    fun `missing job means cancelled`() {
        assertEquals(FstrimFix.JobState.CANCELLED, state("Job not found\n"))
        assertEquals(FstrimFix.JobState.CANCELLED, state("JOB NOT FOUND"))
        assertEquals(
            FstrimFix.JobState.CANCELLED,
            state("Error: Could not find a job in JobStore with {packageName: android, jobId: 808, userId: 0}")
        )
        assertEquals(FstrimFix.JobState.CANCELLED, state("Unknown job"))
    }

    @Test
    fun `queued job is reported as scheduled`() {
        assertEquals(FstrimFix.JobState.SCHEDULED, state("Waiting: C:12 u0 rt=0 ready=true\n"))
        assertEquals(FstrimFix.JobState.SCHEDULED, state("Ready: true"))
        assertEquals(FstrimFix.JobState.SCHEDULED, state("Pending: charging"))
    }

    @Test
    fun `running job is reported first`() {
        assertEquals(FstrimFix.JobState.RUNNING, state("Active: android/com.android.server.MountServiceIdler\n"))
        assertEquals(FstrimFix.JobState.RUNNING, state("Running"))
    }

    @Test
    fun `unknown wording is not mistaken for success`() {
        assertEquals(FstrimFix.JobState.UNKNOWN, state(""))
        assertEquals(FstrimFix.JobState.UNKNOWN, state("Finished: 1234"))
        assertEquals(FstrimFix.JobState.UNKNOWN, state("кракозябры"))
    }

    @Test
    fun `not found about something else is not a cancelled job`() {
        assertEquals(FstrimFix.JobState.UNKNOWN, state("cmd: Can't find service: jobscheduler"))
        assertEquals(FstrimFix.JobState.UNKNOWN, state("Error: package not found: android"))
        assertEquals(FstrimFix.JobState.UNKNOWN, state("/system/bin/sh: cmd: not found"))
        assertEquals(FstrimFix.JobState.UNKNOWN, state("File does not exist"))
        // А про само задание — отмена.
        assertEquals(FstrimFix.JobState.CANCELLED, state("Job 808 not found"))
        assertEquals(FstrimFix.JobState.CANCELLED, state("Could not find job 808"))
    }
}
