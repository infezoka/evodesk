package com.evolute.evodeck.core.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClusterDimTest {

    @Test
    fun clampKeepsRange() {
        assertEquals(0, ClusterDim.clamp(-5))
        assertEquals(100, ClusterDim.clamp(150))
        assertEquals(42, ClusterDim.clamp(42))
        assertEquals(50, ClusterDim.clamp(50.9f))
    }

    @Test
    fun parsesAgentAnswer() {
        assertEquals(50, ClusterDim.parseNow("APPLY_OK evo-carmode cluster 100 -> 50 now=50 ret=null"))
        assertEquals(100, ClusterDim.parseNow("cluster 100 -> 100 now=100 ret=null"))
        assertEquals(0, ClusterDim.parseNow("cluster 50 -> 0 now=0 ret=null"))
        assertNull(ClusterDim.parseNow("APPLY_FAIL evo-carmode no result rc=4"))
    }

    @Test
    fun readTrustsOnlyRealAnswer() {
        assertEquals(70, ClusterDim.parseRead("APPLY_OK evo-carmode cluster 70 now=70"))
        assertEquals(0, ClusterDim.parseRead("APPLY_OK evo-carmode cluster 0 now=0"))
        // Адаптер промолчал: мост подставил now=100.
        assertNull(ClusterDim.parseRead("APPLY_OK evo-carmode cluster  now=100"))
        assertNull(ClusterDim.parseRead("APPLY_FAIL evo-carmode SecurityException"))
        assertNull(ClusterDim.parseRead(""))
    }

    @Test
    fun settleWaitsForDelayedReadback() {
        // Логи 1.118: сразу после записи 10 читается прежнее 75.
        val reads = ArrayDeque(listOf<Int?>(75, 75, null, 10))
        assertEquals(10, ClusterDim.settle(10, { reads.removeFirst() }, {}))
        assertEquals(75, ClusterDim.settle(10, { 75 }, {}))
        assertNull(ClusterDim.settle(10, { null }, {}))
    }

    @Test
    fun failTextForCard() {
        assertEquals("сервис недоступен", ClusterDim.failText("APPLY_FAIL evo-carmode cluster сервис недоступен"))
        assertEquals("нет ответа", ClusterDim.failText("APPLY_FAIL evo-carmode cluster"))
        assertEquals("SecurityException", ClusterDim.failText("APPLY_FAIL evo-carmode SecurityException"))
    }

    @Test
    fun presetsInsideRange() {
        assertEquals(listOf(10, 25, 50, 75, 100), ClusterDim.PRESETS)
        assertEquals("100%", ClusterDim.label(120))
        assertEquals("0%", ClusterDim.label(-1))
    }
}
