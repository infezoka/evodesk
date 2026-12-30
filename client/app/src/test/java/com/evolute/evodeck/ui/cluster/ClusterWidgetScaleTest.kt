package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.layout.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Свой размер каждого виджета приборки (`ClusterWidget.scale`, ключ `"s"`). */
class ClusterWidgetScaleTest {

    private val screen = Zone(0, 0, 1280, 480)

    @Test
    fun newWidgetDefaultsTo100Percent() {
        val w = ClusterWidget("x", ClusterWidget.Kind.CLOCK, Zone(400, 120, 600, 200))
        assertEquals(1.0f, w.scale)
        assertTrue(ClusterLayoutStore.defaults.all { it.scale == ClusterScale.WIDGET_DEFAULT })
    }

    @Test
    fun oldRecordWithoutScaleRestoresDefault() {
        // Запись до 1.82: нет "s" → 100%, остальные флаги как раньше.
        val old = ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, Zone(420, 8, 700, 72), null, null)
        assertEquals(1.0f, old.scale)
        val old2 = ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, Zone(420, 8, 700, 72), true, false, null)
        assertEquals(1.0f, old2.scale)
    }

    @Test
    fun storedScaleIsRestoredAndGarbageFallsBack() {
        val r = Zone(420, 8, 700, 72)
        assertEquals(0.7f, ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, r, null, null, 0.7f).scale)
        assertEquals(1.5f, ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, r, null, null, 1.5f).scale)
        // NaN (optDouble по мусору), вне диапазона, ноль → 100%.
        for (bad in listOf(Float.NaN, 0f, -1f, 0.2f, 3f, Float.POSITIVE_INFINITY)) {
            assertEquals("$bad", 1.0f, ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, r, null, null, bad).scale)
        }
    }

    @Test
    fun storedValueHasNoFloatTail() {
        // encode кладёт в "s" именно это значение.
        assertEquals(0.9, ClusterScale.storedWidget(0.9f), 0.0)
        assertEquals(1.1, ClusterScale.storedWidget(1.1f), 0.0)
        assertEquals(1.0, ClusterScale.storedWidget(Float.NaN), 0.0)
        // Круг encode → decode без потерь для всех шагов.
        for (v in ClusterScale.WIDGET_CHOICES) {
            val back = ClusterWidget.restore("x", ClusterWidget.Kind.CLOCK, Zone(0, 0, 100, 60), null, null,
                ClusterScale.storedWidget(v).toFloat()).scale
            assertEquals(ClusterScale.widgetPercent(v), ClusterScale.widgetPercent(back))
        }
    }

    @Test
    fun stepWidgetMovesOneStepAndStopsAtEdges() {
        assertEquals(1.1f, ClusterScale.stepWidget(1.0f, +1))
        assertEquals(0.9f, ClusterScale.stepWidget(1.0f, -1))
        assertEquals(ClusterScale.WIDGET_MAX, ClusterScale.stepWidget(ClusterScale.WIDGET_MAX, +1))
        assertEquals(ClusterScale.WIDGET_MIN, ClusterScale.stepWidget(ClusterScale.WIDGET_MIN, -1))
        // Значение не из списка — к ближайшему шагу в нужную сторону.
        assertEquals(1.0f, ClusterScale.stepWidget(0.95f, +1))
        assertEquals(0.9f, ClusterScale.stepWidget(0.95f, -1))
    }

    @Test
    fun widgetAt100PercentLooksLikeBefore() {
        // Свой 100% = поведение 1.80 (только общий масштаб).
        val r = Zone(378, 100, 508, 158)
        for (g in ClusterScale.CHOICES) {
            assertEquals("$g", ClusterScale.scaled(r, g), ClusterScale.effective(r, g, 1.0f))
        }
    }

    @Test
    fun effectiveMultipliesGlobalAndOwnAroundCenter() {
        val r = Zone(400, 200, 600, 300) // 200×100, центр (500,250)
        val e = ClusterScale.effective(r, 1.0f, 0.5f)
        assertEquals(100, e.width)
        assertEquals(50, e.height)
        assertEquals(500, (e.left + e.right) / 2)
        assertEquals(250, (e.top + e.bottom) / 2)
        val big = ClusterScale.effective(r, 1.0f, 1.5f)
        assertEquals(300, big.width)
        assertEquals(150, big.height)
        assertEquals(500, (big.left + big.right) / 2)
        // Общий 85% × свой 120% = 102%.
        assertEquals(204, ClusterScale.effective(r, 0.85f, 1.2f).width)
    }

    @Test
    fun enlargedWidgetIsShiftedInsideScreen() {
        for (r in listOf(Zone(0, 0, 200, 80), Zone(1080, 400, 1280, 480), Zone(0, 400, 300, 480))) {
            val e = ClusterScale.effective(r, 1.2f, 1.5f)
            assertTrue("$r → $e", screen.contains(e))
            assertTrue(e.width > r.width)
        }
        // Больше экрана не бывает.
        val huge = ClusterScale.effective(Zone(0, 0, 1280, 480), 1.2f, 1.5f)
        assertEquals(screen, huge)
    }

    @Test
    fun shrunkWidgetKeepsMinimumWindow() {
        val e = ClusterScale.effective(Zone(400, 100, 480, 148), 0.5f, 0.5f)
        assertTrue(e.width >= 64 && e.height >= 40)
    }
}
