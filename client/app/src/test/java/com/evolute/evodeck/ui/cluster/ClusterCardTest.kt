package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.DoorState
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterCardTest {

    private val kinds = Kind.values().filter { it != Kind.MEDIA }

    /** Окна от минимального (64×40) до крупных, включая старые сохранённые размеры. */
    private val sizes = listOf(
        64 to 40, 68 to 41, 80 to 48, 92 to 49, 102 to 75, 102 to 54, 110 to 49, 120 to 88, 136 to 64,
        139 to 54, 170 to 68, 187 to 76, 206 to 41, 220 to 90, 242 to 48, 349 to 41, 410 to 48, 300 to 200
    )

    @Test
    fun rowsNeverOverlapOrLeaveTheCard() {
        for (k in kinds) for ((w, h) in sizes) for (sub in listOf(false, true)) {
            val l = ClusterCardStyle.layout(k, w.toFloat(), h.toFloat(), sub)
            val at = "$k $w×$h sub=$sub $l"
            assertTrue(at, l.textWidth >= 30f)
            assertTrue(at, l.valueSize >= 12f)
            assertTrue(at, l.valueTop >= l.labelBaseline && l.valueBottom <= h - l.padV + 0.01f)
            // Верх цифр ниже подписи, низ — внутри своей строки.
            assertTrue(at, l.valueBaseline - l.valueSize * 0.71f >= l.valueTop - 0.01f)
            assertTrue(at, l.valueBaseline <= l.valueBottom + 0.01f)
            if (l.subSize > 0f && !l.subInline) assertTrue(at, l.subBaseline - l.subSize >= l.valueBottom - 0.01f)
            l.bar?.let { assertTrue(at, it.top >= l.valueBottom && it.bottom <= h - l.padV + 0.01f) }
            l.art?.let {
                assertTrue(at, it.left >= l.padH - 0.01f && it.right <= w - l.padH + 0.01f)
                assertTrue(at, it.top >= l.padV - 0.01f && it.bottom <= h - l.padV + 0.01f)
                if (l.centered) assertTrue(at, it.bottom <= l.valueTop + 0.01f)
                else assertTrue("значок на тексте: $at", it.right < l.textLeft)
            }
        }
    }

    @Test
    fun haloStaysBetweenBorderAndText() {
        for ((w, h) in sizes) {
            val l = ClusterCardStyle.layout(Kind.CLOCK, w.toFloat(), h.toFloat())
            val inner = ClusterCardStyle.HALO_INSET + 1f
            assertTrue(l.padV >= inner && l.padH >= inner)
            for (i in 0..200) {
                val (x, y) = ClusterOrbit.haloPoint(i / 200f, w.toFloat(), h.toFloat(), 3.5f, 10.5f)
                assertTrue(x in 3.49f..w - 3.49f && y in 3.49f..h - 3.49f)
                val inText = x > l.padH && x < w - l.padH && y > l.padV + 1f && y < h - l.padV - 1f
                assertFalse("луна на тексте $w×$h $x,$y", inText)
            }
        }
        // Замкнута и без рывков.
        var p = ClusterOrbit.haloPoint(0f, 120f, 88f, 3.5f, 10.5f)
        for (i in 1..400) {
            val q = ClusterOrbit.haloPoint(i / 400f, 120f, 88f, 3.5f, 10.5f)
            assertTrue(Math.hypot((q.first - p.first).toDouble(), (q.second - p.second).toDouble()) < 1.5)
            p = q
        }
    }

    @Test
    fun allCardsOfOneSizeShareTheSameFrame() {
        val l = kinds.filter { it != Kind.BRAKE && it != Kind.DOORS }
            .map { ClusterCardStyle.layout(it, 102f, 75f) }
        assertEquals(1, l.map { it.labelSize to it.labelBaseline }.toSet().size)
        assertEquals(1, l.map { it.padH to it.padV }.toSet().size)
        // Полоса топлива забирает строку снизу, остальные — один кегль и одна базовая линия.
        assertEquals(1, l.filter { it.bar == null }.map { it.valueSize to it.valueBaseline }.toSet().size)
    }

    @Test
    fun arrangedCellsAreReadableForEveryKindAtDefaultScale() {
        for (k in kinds) for (c in ClusterArrange.CELLS) {
            val w = ClusterWidget("x", k, c)
            assertTrue("$k ${c.width}×${c.height}", ClusterArrange.readable(w, ClusterScale.DEFAULT))
        }
    }

    @Test
    fun valueAndUnitAreSplit() {
        assertEquals(ClusterCardText.Value("−12", "кВт"), ClusterCardText.split("−12 кВт"))
        assertEquals(ClusterCardText.Value("64", "%"), ClusterCardText.split("64%"))
        assertEquals(ClusterCardText.Value("≈684", "км"), ClusterCardText.split("≈684 км"))
        assertEquals(ClusterCardText.Value("0?", ""), ClusterCardText.split("0?"))
        assertEquals(ClusterCardText.Value("12:48", ""), ClusterCardText.split("12:48"))
        assertEquals("0 кВт", ClusterCardText.fmt("%.0f кВт", -0.3))
        assertEquals("−1 кВт", ClusterCardText.fmt("%.0f кВт", -0.6))
        assertEquals("-", 1, ClusterCardText.fmt("%.1f кВт", -0.5).count { it == '−' })
    }

    @Test
    fun staleDataShowsDashNotOldValue() {
        val stale = ClusterData.SAMPLE.copy(fresh = false)
        for (k in kinds - setOf(Kind.CLOCK, Kind.CAMERA, Kind.BRAKE)) {
            val c = ClusterCardContent.of(k, stale)
            assertEquals("$k", listOf("—"), c.values)
            assertTrue("$k", c.muted)
            assertNull("$k", c.sub)
            assertNull("$k", c.bar)
        }
        assertEquals(ClusterOrbit.NO_DATA, ClusterCardContent.of(Kind.BATTERY, stale).gauge)
        assertEquals(listOf("12:48"), ClusterCardContent.of(Kind.CLOCK, stale).values)
    }

    @Test
    fun missingSignalsAreDashes() {
        val empty = ClusterData(fresh = true)
        for (k in kinds - setOf(Kind.CLOCK)) assertEquals("$k", "—", ClusterCardContent.of(k, empty).values.first())
    }

    @Test
    fun sampleFillsEveryKind() {
        for (k in kinds - setOf(Kind.COOLANT)) {
            assertFalse("$k", ClusterCardContent.of(k, ClusterData.SAMPLE).values.first() == "—")
        }
    }

    @Test
    fun energyModeGoesToLabel() {
        fun e(rpm: Double?, kw: Double?, speed: Int? = 50) =
            ClusterCardContent.of(Kind.ENERGY, ClusterData(fresh = true, engineRpm = rpm, powerKw = kw, speed = speed))
                .let { it.labels.first() to it.values.first() }
        assertEquals("Заряд ВВБ" to "14.5 кВт", e(1500.0, -14.5))
        assertEquals("Расход ВВБ" to "6.0 кВт", e(1500.0, 6.0))
        assertEquals("Рекуперация" to "12.0 кВт", e(0.0, -12.0))
        assertEquals("стоя — зарядка", "Заряд ВВБ" to "4.0 кВт", e(0.0, -4.0, speed = 0))
        assertEquals("обороты неизвестны", "Заряд ВВБ" to "4.0 кВт", e(null, -4.0))
        assertEquals("Энергия ДВС" to "0.0 кВт", e(0.0, 0.4))
        assertEquals("Энергия ДВС" to "—", e(null, null))
    }

    @Test
    fun rangeKeepsSecondLineOrHidesIt() {
        val d = ClusterData(fresh = true, range = RangeSignals.Range(null, 20, 912))
        val c = ClusterCardContent.of(Kind.RANGE, d)
        assertEquals("≈932 км", c.values.first())
        assertEquals("EV 20 · топливо 912", c.sub)
        assertTrue("длинная низкая — справа", ClusterCardStyle.layout(Kind.RANGE, 349f, 41f, true).subInline)
        assertFalse(ClusterCardStyle.layout(Kind.RANGE, 220f, 90f, true).subInline)
        assertEquals("низкая узкая — только итог", 0f, ClusterCardStyle.layout(Kind.RANGE, 102f, 41f, true).subSize, 0f)
    }

    @Test
    fun manyOpenDoorsHaveShortText() {
        val d = ClusterData(fresh = true, doors = DoorState(fl = true, fr = true, rl = false, rr = false, trunk = true, frunk = true, locked = false))
        assertEquals(listOf("Двери · багажник · капот", "Открыто: 4"), ClusterCardContent.of(Kind.DOORS, d).values)
        val one = d.copy(doors = DoorState(fl = true, fr = false, rl = false, rr = false, trunk = false, frunk = false, locked = null))
        assertEquals(listOf("Дверь"), ClusterCardContent.of(Kind.DOORS, one).values)
    }

    @Test
    fun iconGivesWayToValue() {
        assertNull(ClusterCardStyle.layout(Kind.BATTERY, 102f, 75f).art)
        assertNotNull(ClusterCardStyle.layout(Kind.BATTERY, 220f, 90f).art)
        assertNotNull("тормоз узнаётся по значку", ClusterCardStyle.layout(Kind.BRAKE, 102f, 75f).art)
    }
}
