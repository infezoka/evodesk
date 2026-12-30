package com.evolute.evodeck.core.wheel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Детектор двойного нажатия: агент присылает SINGLE/LONG, DOUBLE рождается
 * здесь. Время подменяем вручную — тест без таймеров и Android.
 */
class WheelGestureDetectorTest {

    private var now = 1_000L
    private val detector = WheelGestureDetector(windowMs = 350) { now }

    @Test
    fun singleWaitsForWindowThenFires() {
        assertTrue(detector.onGesture(85, WheelGesture.SINGLE).isEmpty())
        assertTrue(detector.hasPending)
        assertEquals(85, detector.pendingKeyCode)

        now += 200
        assertTrue(detector.tick().isEmpty())

        now += 200 // 400 мс > окна
        val fired = detector.tick()
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.SINGLE)), fired)
        assertFalse(detector.hasPending)
    }

    @Test
    fun secondSingleInsideWindowIsDouble() {
        assertTrue(detector.onGesture(85, WheelGesture.SINGLE).isEmpty())
        now += 180
        val fired = detector.onGesture(85, WheelGesture.SINGLE)
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.DOUBLE)), fired)
        assertFalse(detector.hasPending)

        // Одиночное действие отменено: таймер больше ничего не выдаёт.
        now += 1_000
        assertTrue(detector.tick().isEmpty())
    }

    @Test
    fun secondSingleAfterWindowFiresSingleThenBuffersNew() {
        detector.onGesture(85, WheelGesture.SINGLE)
        now += 351
        val fired = detector.onGesture(85, WheelGesture.SINGLE)
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.SINGLE)), fired)
        assertTrue(detector.hasPending)

        now += 400
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.SINGLE)), detector.tick())
    }

    @Test
    fun singleOfAnotherKeyFlushesPreviousInOrder() {
        detector.onGesture(85, WheelGesture.SINGLE)
        now += 100
        val fired = detector.onGesture(87, WheelGesture.SINGLE)
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.SINGLE)), fired)
        assertEquals(87, detector.pendingKeyCode)
    }

    @Test
    fun longFlushesPendingSingleAndFiresImmediately() {
        detector.onGesture(231, WheelGesture.SINGLE)
        now += 120
        val fired = detector.onGesture(231, WheelGesture.LONG)
        assertEquals(
            listOf(
                WheelGestureDetector.Fired(231, WheelGesture.SINGLE),
                WheelGestureDetector.Fired(231, WheelGesture.LONG)
            ),
            fired
        )
        assertFalse(detector.hasPending)
    }

    @Test
    fun longWithoutPendingFiresAlone() {
        assertEquals(
            listOf(WheelGestureDetector.Fired(88, WheelGesture.LONG)),
            detector.onGesture(88, WheelGesture.LONG)
        )
    }

    @Test
    fun doubleOnDifferentKeyDoesNotCombine() {
        detector.onGesture(85, WheelGesture.SINGLE)
        now += 50
        val fired = detector.onGesture(85, WheelGesture.SINGLE)
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.DOUBLE)), fired)
    }

    @Test
    fun resetDropsPending() {
        detector.onGesture(85, WheelGesture.SINGLE)
        detector.reset()
        assertFalse(detector.hasPending)
        now += 1_000
        assertTrue(detector.tick().isEmpty())
        assertNull(detector.pendingKeyCode)
    }

    @Test
    fun earlyTimerGetsRemainingDelay() {
        assertNull(detector.dueInMs())
        detector.onGesture(85, WheelGesture.SINGLE)
        assertEquals(350L, detector.dueInMs())
        // Таймер Handler'а сработал на 1 мс раньше часов детектора: одиночное не выдано,
        // но сервис узнаёт, через сколько поставить таймер снова.
        now += 349
        assertTrue(detector.tick().isEmpty())
        assertEquals(1L, detector.dueInMs())
        now += 1
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.SINGLE)), detector.tick())
        assertNull(detector.dueInMs())
    }

    @Test
    fun flushForcesPendingSingle() {
        detector.onGesture(85, WheelGesture.SINGLE)
        now += 10
        assertEquals(listOf(WheelGestureDetector.Fired(85, WheelGesture.SINGLE)), detector.flush())
        assertFalse(detector.hasPending)
    }
}
