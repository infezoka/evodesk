package com.evolute.evodeck.core.power

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Один ensure на SCREEN_ON на все процессы: приёмник PowerGate есть и в основном
 * процессе, и в `:cluster`, поэтому второй вызов в окне [CamRestFailsafe.DEDUP_MS] — повтор.
 */
class CamRestFailsafeTest {

    @Test
    fun firstEnsureIsDue() {
        assertTrue(CamRestFailsafe.due(null, 50_000L))
        assertTrue(CamRestFailsafe.due(0L, 50_000L))
    }

    @Test
    fun secondProcessInsideWindowIsSkipped() {
        assertFalse(CamRestFailsafe.due(100_000L, 100_500L))
        assertFalse(CamRestFailsafe.due(100_000L, 100_000L + CamRestFailsafe.DEDUP_MS - 1))
        assertTrue(CamRestFailsafe.due(100_000L, 100_000L + CamRestFailsafe.DEDUP_MS))
    }

    @Test
    fun stampFromPreviousBootDoesNotBlock() {
        // elapsedRealtime после ребута меньше отметки прошлой загрузки.
        assertTrue(CamRestFailsafe.due(5_000_000L, 30_000L))
    }
}
