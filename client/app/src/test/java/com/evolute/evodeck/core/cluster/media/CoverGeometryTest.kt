package com.evolute.evodeck.core.cluster.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая логика карточки медиа на приборке: кроп обложки, политика паузы/очистки,
 * обрезка метаданных и кэш. Без Android — проверяется на JVM.
 */
class CoverGeometryTest {

    @Test
    fun wideSourceIsCroppedOnSides() {
        // 1000×500 → квадрат 500×500 по центру.
        val c = CoverGeometry.crop(1000, 500, 200, 200)!!
        assertEquals(250, c.left)
        assertEquals(0, c.top)
        assertEquals(500, c.width)
        assertEquals(500, c.height)
    }

    @Test
    fun tallSourceIsCroppedTopAndBottom() {
        // 400×800 → квадрат 400×400 по центру.
        val c = CoverGeometry.crop(400, 800, 200, 200)!!
        assertEquals(0, c.left)
        assertEquals(200, c.top)
        assertEquals(400, c.width)
        assertEquals(400, c.height)
    }

    @Test
    fun nonSquareTargetKeepsTargetAspect() {
        // Цель 200×100 (2:1): из квадрата 400×400 берём полосу 400×200.
        val c = CoverGeometry.crop(400, 400, 200, 100)!!
        assertEquals(0, c.left)
        assertEquals(100, c.top)
        assertEquals(400, c.width)
        assertEquals(200, c.height)
        assertEquals(2.0, c.width.toDouble() / c.height, 0.001)
    }

    @Test
    fun degenerateSizesGiveNull() {
        assertNull(CoverGeometry.crop(0, 100, 100, 100))
        assertNull(CoverGeometry.crop(100, -1, 100, 100))
        assertNull(CoverGeometry.crop(100, 100, 0, 100))
    }

    @Test
    fun cropNeverExceedsSource() {
        // Узкая цель из широкого источника: режем только по бокам.
        val c = CoverGeometry.crop(1024, 100, 50, 400)!!
        assertTrue(c.left >= 0)
        assertTrue(c.left + c.width <= 1024)
        assertEquals(100, c.height)
        assertEquals(1024, c.left * 2 + c.width)
    }

    @Test
    fun progressIsClampedAndNullWithoutDuration() {
        assertNull(CoverGeometry.progress(10_000, 0))
        assertEquals(0f, CoverGeometry.progress(0, 100)!!, 0.0001f)
        assertEquals(0.5f, CoverGeometry.progress(50, 100)!!, 0.0001f)
        assertEquals(1f, CoverGeometry.progress(500, 100)!!, 0.0001f)
        assertEquals(0f, CoverGeometry.progress(-5, 100)!!, 0.0001f)
    }

    @Test
    fun squareSideHandlesDegenerate() {
        assertEquals(80, CoverGeometry.squareSide(300, 80))
        assertEquals(0, CoverGeometry.squareSide(0, 80))
    }
}
