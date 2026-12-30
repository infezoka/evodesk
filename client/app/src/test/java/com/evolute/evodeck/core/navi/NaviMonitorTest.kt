package com.evolute.evodeck.core.navi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Камера/знак живут по TTL: обновление одного поля не продлевает другое. */
class NaviMonitorTest {

    private val now = 1_000_000L

    @Test
    fun staleCameraDiesWhileFreshLimitSurvives() {
        val s = NaviMonitor.State(
            title = "Радар",
            descr = "контроль скорости",
            distance = "300 м",
            limit = "60",
            current = "54",
            cameraAt = now - 20_000L,
            limitAt = now - 500L,
            currentAt = now - 500L,
            updatedAt = now - 500L
        )
        val fresh = s.fresh(now)

        assertNull(fresh.title)
        assertNull(fresh.descr)
        assertNull(fresh.distance)
        assertEquals("60", fresh.limit)
        assertEquals("54", fresh.current)
        assertFalse(fresh.hasCamera)
        assertTrue(fresh.hasAny)
    }

    @Test
    fun freshCameraIsKept() {
        val s = NaviMonitor.State(
            title = "Радар",
            distance = "300 м",
            cameraAt = now - 1_000L,
            limitAt = now - 1_000L,
            updatedAt = now - 1_000L
        )
        val fresh = s.fresh(now)

        assertEquals("Радар", fresh.title)
        assertEquals("300 м", fresh.distance)
        assertTrue(fresh.hasCamera)
        assertTrue(fresh.hasAny)
    }

    @Test
    fun timestampsFromFutureAreStale() {
        // Часы ушли назад (синхронизация после старта): метки камеры/знака «из будущего».
        val s = NaviMonitor.State(
            title = "Радар",
            distance = "300 м",
            limit = "60",
            current = "54",
            cameraAt = now + 3_600_000L,
            limitAt = now + 1L,
            currentAt = now,
            updatedAt = now + 3_600_000L
        )
        val fresh = s.fresh(now)

        assertNull(fresh.title)
        assertNull(fresh.distance)
        assertNull(fresh.limit)
        assertEquals("54", fresh.current)
        assertFalse(s.cameraFresh(now))
        assertTrue(s.currentFresh(now))
    }

    @Test
    fun everythingStaleIsEmpty() {
        val s = NaviMonitor.State(
            title = "Радар",
            limit = "60",
            cameraAt = now - 20_000L,
            limitAt = now - 20_000L,
            updatedAt = now - 20_000L
        )
        val fresh = s.fresh(now)

        assertFalse(fresh.hasAny)
        assertNull(fresh.title)
        assertNull(fresh.limit)
    }
}
