package com.evolute.evodeck.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Удержание карточки для входа в правку: время и отмена при сдвиге. */
class EditHoldTest {

    private val slop = 24f

    @Test
    fun timeoutLongerThanSystemButRespectsAccessibility() {
        assertEquals(950L, EditHold.timeoutMs(400L))
        assertEquals(950L, EditHold.timeoutMs(500L))
        assertEquals("в системе задано дольше", 1500L, EditHold.timeoutMs(1500L))
    }

    @Test
    fun jitterDoesNotCancel() {
        val h = EditHold()
        h.update(1, 100f, 100f, slop)
        h.update(1, 110f, 95f, slop)
        h.update(1, 124f, 100f, slop)
        assertFalse(h.canceled)
    }

    @Test
    fun moveCancelsUntilRelease() {
        val h = EditHold()
        h.update(1, 100f, 100f, slop)
        h.update(1, 100f, 130f, slop)
        assertTrue(h.canceled)
        // Вернулся на место — всё равно отменено.
        h.update(1, 100f, 100f, slop)
        assertTrue(h.canceled)
        h.update(0, 0f, 0f, slop)
        assertFalse(h.canceled)
        // Новое касание отсчитывается от своей точки.
        h.update(1, 500f, 500f, slop)
        assertFalse(h.canceled)
    }

    @Test
    fun secondFingerCancels() {
        val h = EditHold()
        h.update(1, 10f, 10f, slop)
        h.update(2, 10f, 10f, slop)
        assertTrue(h.canceled)
        h.update(1, 10f, 10f, slop)
        assertTrue("остался один палец — жест всё ещё отменён", h.canceled)
    }

    @Test
    fun noTouchMeansAllowed() {
        // Долгое нажатие из TalkBack приходит без касания.
        assertFalse(EditHold().canceled)
    }
}
