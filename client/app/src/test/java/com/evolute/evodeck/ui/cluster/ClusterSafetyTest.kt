package com.evolute.evodeck.ui.cluster

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Перезагрузка не должна считаться падением слоя приборки (ClusterSafety.begin). */
class ClusterSafetyTest {

    @Test
    fun bootCountChangeIsReboot() {
        assertTrue(ClusterSafety.rebootedBetween("bc:101", "bc:102", 57_748L, 20_000L))
        // Даже если новая сессия началась позже старого uptime, смена BOOT_COUNT — ребут.
        assertTrue(ClusterSafety.rebootedBetween("bc:101", "bc:102", 30_000L, 35_000L))
    }

    @Test
    fun sameBootAndUptimeAfterStartIsCrash() {
        assertFalse(ClusterSafety.rebootedBetween("bc:102", "bc:102", 30_000L, 35_000L))
    }

    @Test
    fun oldFilesFallbackToUptime() {
        assertTrue("uptime меньше started — была перезагрузка", ClusterSafety.rebootedBetween("", "", 57_748L, 20_000L))
        assertFalse(ClusterSafety.rebootedBetween("", "", 30_000L, 35_000L))
        assertFalse(ClusterSafety.rebootedBetween("", "", 0L, 35_000L))
    }
}
