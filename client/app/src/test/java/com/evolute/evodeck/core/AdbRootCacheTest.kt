package com.evolute.evodeck.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Кэш «root подтверждён недавно» верен только при uid=0 текущего adbd: после чужого
 * перезапуска adbd от shell (uid 2000) или без ответа — полная проверка и `root:`.
 */
class AdbRootCacheTest {

    @Test
    fun trustsOnlyRootUid() {
        assertTrue(AdbRootCache.trust(0))
        assertFalse(AdbRootCache.trust(2000))
        assertFalse(AdbRootCache.trust(null))
    }

    @Test
    fun lostRootStillLimitedByPolicy() {
        // Кэш сброшен → дальше решает AdbRootPolicy: cooldown между попытками root: сохраняется.
        var now = 1_000L
        val s = AdbRootPolicy.State(clock = { now })
        s.markRoot()
        assertFalse(s.needsCheck())
        assertTrue(s.claimAttempt())
        now += 1_000L
        assertFalse(s.claimAttempt())
        now += AdbRootPolicy.COOLDOWN_MS
        assertTrue(s.claimAttempt())
    }
}
