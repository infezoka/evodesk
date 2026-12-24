package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.DoorState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorStatusTest {

    private val closed = DoorState(false, false, false, false, false, false, true)

    @Test
    fun labels() {
        assertEquals("—", DoorStatus.label(null))
        assertEquals("—", DoorStatus.label(DoorState.UNKNOWN))
        assertEquals("Всё закрыто", DoorStatus.label(closed))
        assertEquals("Дверь", DoorStatus.label(closed.copy(fl = true)))
        assertEquals("Двери", DoorStatus.label(closed.copy(fl = true, rr = true)))
        assertEquals("Багажник", DoorStatus.label(closed.copy(trunk = true)))
        assertEquals("Двери · багажник", DoorStatus.label(closed.copy(fr = true, rl = true, trunk = true)))
        assertEquals("Капот", DoorStatus.label(closed.copy(frunk = true)))
        // Часть неизвестна, открытых нет — не «всё закрыто».
        assertEquals("Закрыто", DoorStatus.label(closed.copy(rr = null)))
        // Неизвестный капот не мешает «всё закрыто».
        assertEquals("Всё закрыто", DoorStatus.label(closed.copy(frunk = null)))
    }

    @Test
    fun labelsHaveNoEmoji() {
        val all = listOf(
            null, DoorState.UNKNOWN, closed, closed.copy(fl = true), closed.copy(trunk = true, fr = true),
            closed.copy(frunk = true), closed.copy(rr = null)
        ).map { DoorStatus.label(it) + (DoorStatus.note(it) ?: "") }
        for (s in all) {
            assertTrue(s, s.all { it.code < 0x2190 || it == '—' || it == '·' })
        }
    }

    @Test
    fun noteIsLockOnly() {
        assertEquals("заперто", DoorStatus.note(closed))
        assertEquals("не заперто", DoorStatus.note(closed.copy(locked = false)))
        assertNull(DoorStatus.note(closed.copy(locked = null)))
        assertNull(DoorStatus.note(null))
    }

    @Test
    fun accentAndMotion() {
        assertEquals(DoorStatus.COLOR_IDLE, DoorStatus.accent(closed, moving = true))
        assertEquals(DoorStatus.COLOR_OPEN, DoorStatus.accent(closed.copy(fl = true), moving = false))
        assertEquals(DoorStatus.COLOR_MOVING, DoorStatus.accent(closed.copy(fl = true), moving = true))
        assertTrue(DoorStatus.moving(5))
        assertFalse(DoorStatus.moving(0))
        assertFalse(DoorStatus.moving(null))
        // Пульсация только если что-то открыто и включена анимация.
        assertFalse(DoorStatus.pulses(closed, animated = true))
        assertFalse(DoorStatus.pulses(null, animated = true))
        assertFalse(DoorStatus.pulses(closed.copy(trunk = true), animated = false))
        assertTrue(DoorStatus.pulses(closed.copy(trunk = true), animated = true))
    }

    @Test
    fun pulseIsSmoothAndBounded() {
        var prev = DoorStatus.pulse(0)
        assertEquals(1f, prev, 1e-4f)
        assertEquals(DoorStatus.PULSE_MIN, DoorStatus.pulse(DoorStatus.PULSE_MS / 2), 1e-4f)
        for (t in 0L..DoorStatus.PULSE_MS step DoorStatus.FRAME_MS) {
            val p = DoorStatus.pulse(t)
            assertTrue(p in DoorStatus.PULSE_MIN..1f)
            // За кадр яркость меняется не больше чем на 7 % — без мерцания.
            assertTrue("jump at $t", kotlin.math.abs(p - prev) < 0.07f)
            prev = p
        }
        assertEquals(1f, DoorStatus.pulse(123, periodMs = 0))
    }

    @Test
    fun paletteKeepsCosmosAndFollowsOtherSkins() {
        assertTrue(DoorPalette.of(ClusterSkin.COSMOS) === DoorPalette.DEFAULT)
        for (s in ClusterSkin.ALL.filter { it.id != ClusterSkin.DEFAULT_ID }) {
            val p = DoorPalette.of(s)
            assertEquals(s.id, s.muted, p.idle)
            assertEquals(s.id, s.warn, p.open)
            assertEquals(s.id, s.danger, p.moving)
            assertEquals(s.id, s.cardTop, p.glassTop)
        }
    }
}
