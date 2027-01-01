package com.evolute.evodeck.ui.cluster

import org.junit.Assert.assertEquals
import org.junit.Test

/** Решения сторожа приборки по таймлайнам: поздний сигнал, зависание, штатный BYE. */
class ClusterGuardPolicyTest {

    private fun state(
        now: Long,
        bound: Boolean = false,
        cleanBye: Boolean = false,
        startedAt: Long = 0L,
        binderSince: Long = 0L,
        binderBeat: Long = 0L,
        binderPid: Int = 0,
        staleHits: Int = 0,
        sessionOpen: Boolean = true
    ) = ClusterGuardPolicy.State(
        now, startedAt, bound, cleanBye, binderSince, binderBeat, binderPid, staleHits, sessionOpen
    )

    @Test
    fun firstBeatAfterGraceResumesAndLaterHangIsCaught() {
        // Сигнал опоздал, но пришёл до проверки: отсчёт grace и опрос начинаются заново.
        val first = ClusterGuardPolicy.decide(
            state(now = 7_000, bound = true, binderSince = 7_000, binderBeat = 7_000, binderPid = 42)
        )
        assertEquals(ClusterGuardPolicy.Action.WAIT, first.action)
        assertEquals(0, first.staleHits)
        val grace = ClusterGuardPolicy.decide(
            state(now = 12_000, bound = true, binderSince = 7_000, binderBeat = 7_000, binderPid = 42)
        )
        assertEquals(ClusterGuardPolicy.Action.WAIT, grace.action)
        val stale1 = ClusterGuardPolicy.decide(
            state(now = 13_000, bound = true, binderSince = 7_000, binderBeat = 7_000, binderPid = 42)
        )
        assertEquals(ClusterGuardPolicy.Action.WAIT, stale1.action)
        assertEquals(1, stale1.staleHits)
        val stale2 = ClusterGuardPolicy.decide(
            state(now = 14_000, bound = true, binderSince = 7_000, binderBeat = 7_000, binderPid = 42, staleHits = 1)
        )
        assertEquals(ClusterGuardPolicy.Action.RESTORE_PID, stale2.action)
    }

    @Test
    fun noSignalWithOpenSessionRestoresLayerOnce() {
        val d = ClusterGuardPolicy.decide(state(now = 7_000, sessionOpen = true))
        assertEquals(ClusterGuardPolicy.Action.RESTORE_TARGET, d.action)
    }

    @Test
    fun noSignalWithoutSessionDoesNotKillAnyone() {
        val d = ClusterGuardPolicy.decide(state(now = 7_000, sessionOpen = false))
        assertEquals(ClusterGuardPolicy.Action.STOP, d.action)
    }

    @Test
    fun staleBindingWithoutPidRestoresByProcessName() {
        val d = ClusterGuardPolicy.decide(
            state(now = 14_000, bound = true, binderSince = 7_000, binderBeat = 7_000, binderPid = 0, staleHits = 1)
        )
        assertEquals(ClusterGuardPolicy.Action.RESTORE_TARGET, d.action)
    }

    @Test
    fun unbindAfterRestoreOrCleanByeDoesNotWriteSecondCrash() {
        assertEquals(false, ClusterGuardPolicy.noteCrashOnUnbind(restoring = true, cleanBye = false, lastBeat = 0L))
        assertEquals(false, ClusterGuardPolicy.noteCrashOnUnbind(restoring = false, cleanBye = true, lastBeat = 0L))
        assertEquals(false, ClusterGuardPolicy.noteCrashOnUnbind(restoring = false, cleanBye = false, lastBeat = -1L))
        assertEquals(true, ClusterGuardPolicy.noteCrashOnUnbind(restoring = false, cleanBye = false, lastBeat = 0L))
    }

    @Test
    fun cleanByeStopsWithoutCrashEvenIfSessionFileIsStillOpen() {
        val d = ClusterGuardPolicy.decide(state(now = 1_000, cleanBye = true, sessionOpen = true))
        assertEquals(ClusterGuardPolicy.Action.STOP, d.action)
    }
}
