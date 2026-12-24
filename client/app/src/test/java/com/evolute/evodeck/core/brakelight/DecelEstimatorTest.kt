package com.evolute.evodeck.core.brakelight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class DecelEstimatorTest {

    @Test
    fun linearBrakingIsExact() {
        val e = DecelEstimator()
        for (i in 0..5) e.add(i * 100L, 60.0 - 1.5 * 3.6 * i * 0.1)
        assertEquals(1.5, e.decel()!!, 1e-9)
    }

    @Test
    fun needsWindowCoverage() {
        val e = DecelEstimator()
        e.add(0, 60.0)
        e.add(100, 59.0)
        assertNull("2 точки", e.decel())
        e.add(200, 58.0)
        assertNull("охват 200 мс < 300", e.decel())
        e.add(300, 57.0)
        assertNotNull(e.decel())
    }

    @Test
    fun windowIs400to500ms() {
        assertEquals(500L, DecelEstimator(2_000).windowMs)
        assertEquals(400L, DecelEstimator(100).windowMs)
        val e = DecelEstimator(500)
        for (i in 0..20) e.add(i * 100L, 60.0)
        assertEquals(6, e.samples)
    }

    @Test
    fun onePerSecondGivesNoEstimate() {
        val e = DecelEstimator()
        for (i in 0..10) {
            e.add(i * 1_000L, 60.0 - i * 5)
            assertNull(e.decel())
        }
    }

    @Test
    fun integerQuantizationAtConstantSpeedStaysBelowHysteresis() {
        // Истинная скорость ≈60.5 км/ч, Int-скорость прыгает 60/61.
        val e = DecelEstimator()
        val rnd = Random(42)
        var maxAbs = 0.0
        for (i in 0..2_000) {
            val trueV = 60.5 + (rnd.nextDouble() - 0.5) * 0.4
            e.add(i * 100L, Math.round(trueV).toDouble())
            e.decel()?.let { maxAbs = maxOf(maxAbs, kotlin.math.abs(it)) }
        }
        assertTrue("max |decel| = $maxAbs", maxAbs < 1.0)
        // Худший случай: один шаг 1 км/ч посередине окна.
        val step = DecelEstimator()
        listOf(61, 61, 61, 60, 60, 60).forEachIndexed { i, v -> step.add(i * 100L, v.toDouble()) }
        assertTrue(step.decel()!! < 1.0)
    }

    @Test
    fun integerBraking2IsDetectedWithin300ms() {
        val e = DecelEstimator()
        for (i in 0..3) e.add(i * 100L, Math.round(60.0 - 2.0 * 3.6 * i * 0.1).toDouble())
        assertTrue(e.decel()!! >= 1.3)
    }

    @Test
    fun timeGoingBackResets() {
        val e = DecelEstimator()
        for (i in 0..5) e.add(i * 100L, 60.0 - i)
        e.add(200, 50.0)
        assertEquals(1, e.samples)
        assertNull(e.decel())
    }

    @Test
    fun nanResets() {
        val e = DecelEstimator()
        for (i in 0..5) e.add(i * 100L, 60.0)
        e.add(600, Double.NaN)
        assertEquals(0, e.samples)
    }
}
