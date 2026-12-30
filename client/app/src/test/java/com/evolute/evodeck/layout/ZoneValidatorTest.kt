package com.evolute.evodeck.layout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ZoneValidatorTest {

    /** Строгий режим B1 (до 1.82): белый список, отступ 16 px, без пересечений. */
    private val spec = LayoutSpec.CLUSTER_STRICT

    /** Рабочий режим приборки с 1.82: свободное размещение. */
    private val free = LayoutSpec.CLUSTER

    // ---- свободное размещение (LayoutSpec.CLUSTER) ----

    @Test
    fun clusterSpecIsFreePlacementWithSameLimits() {
        assertFalse(free.enforceZones)
        assertTrue(free.allowOverlap)
        assertEquals(1280, free.width)
        assertEquals(480, free.height)
        assertEquals(11, free.maxWidgets)
        assertEquals(80, free.minWidth)
        assertEquals(48, free.minHeight)
        // Схема штатной приборки сохранена (рисуется в редакторе), но не запрещает.
        assertEquals(free.forbidden, free.stockZones)
        assertEquals(5, free.stockZones.size)
    }

    @Test
    fun freeAllowsWidgetOverEveryStockZone() {
        // Карта, медиа, звонок, резервный индикатор и шкала — всё можно перекрыть.
        for (z in free.stockZones) {
            val l = z.left.coerceAtMost(free.width - 80)
            val t = z.top.coerceAtMost(free.height - 48)
            val r = validate(w("over", l, t, maxOf(z.right, l + 80), maxOf(z.bottom, t + 48)), s = free)
            assertTrue("$z: ${r.violations}", r.ok)
        }
        assertTrue(validate(w("map", 100, 100, 350, 380), s = free).ok)
        assertTrue(validate(w("media", 940, 130, 1170, 350), s = free).ok)
    }

    @Test
    fun freeAllowsAnyPointOfScreenIncludingCorners() {
        assertTrue(validate(w("tl", 0, 0, 80, 48), s = free).ok)
        assertTrue(validate(w("br", 1200, 432, 1280, 480), s = free).ok)
        assertTrue(validate(w("all", 0, 0, 1280, 480), s = free).ok)
        // Между allowed-зонами B1 — тоже можно.
        assertTrue(validate(w("span", 450, 60, 650, 140), s = free).ok)
    }

    @Test
    fun freeAllowsOverlappingWidgets() {
        val r = validate(w("a", 450, 10, 650, 70), w("b", 600, 10, 800, 70), s = free)
        assertTrue(r.violations.toString(), r.ok)
    }

    @Test
    fun freeStillRejectsOffScreenTooSmallAndTooMany() {
        assertEquals(listOf(Violation.OUT_OF_BOUNDS), validate(w("off", 1200, 400, 1300, 480), s = free).violations)
        assertTrue(Violation.OUT_OF_BOUNDS in validate(w("neg", -1, 0, 100, 60), s = free).violations)
        assertEquals(listOf(Violation.TOO_SMALL), validate(w("tiny", 0, 0, 79, 48), s = free).violations)
        assertEquals(listOf(Violation.TOO_SMALL), validate(w("flat", 0, 0, 200, 47), s = free).violations)
        val twelve = (0 until 12).map { i -> w("c$i", 0, 0, 100, 60) }
        assertEquals(listOf(Violation.TOO_MANY), ZoneValidator.validate(free, twelve).violations)
        val eleven = twelve.take(11)
        assertTrue(ZoneValidator.validate(free, eleven).ok)
    }

    @Test
    fun layoutValidInStrictModeIsValidInFreeMode() {
        // Старые раскладки (строгие зоны B1) грузятся без потери.
        val old = listOf(inTop, inCenter, inBottomLeft, inBottomRight)
        assertTrue(ZoneValidator.validate(spec, old).ok)
        assertTrue(ZoneValidator.validate(free, old).ok)
    }

    // ---- строгий режим B1 (CLUSTER_STRICT) ----

    private fun w(id: String, l: Int, t: Int, r: Int, b: Int) =
        WidgetPlacement(id, "test", Zone(l, t, r, b))

    private fun validate(vararg ws: WidgetPlacement, s: LayoutSpec = spec) =
        ZoneValidator.validate(s, ws.toList())

    // Валидные виджеты по одному на каждую allowed-зону.
    private val inTop = w("top", 450, 10, 650, 70)          // allowed #1
    private val inCenter = w("center", 450, 130, 800, 300)  // allowed #2
    private val inBottomLeft = w("bl", 10, 400, 500, 470)   // allowed #3
    private val inBottomRight = w("br", 800, 425, 1200, 480) // allowed #4

    @Test
    fun emptyLayoutIsValid() {
        val r = validate()
        assertTrue(r.ok)
        assertTrue(r.violations.isEmpty())
    }

    @Test
    fun widgetInsideAllowedZoneWithoutIntersectionsPasses() {
        val r = validate(inCenter)
        assertTrue(r.violations.toString(), r.ok)
        assertTrue(r.violations.isEmpty())
    }

    @Test
    fun eachAllowedZoneAcceptsItsWidget() {
        for (widget in listOf(inTop, inCenter, inBottomLeft, inBottomRight)) {
            val r = validate(widget)
            assertTrue("${widget.id}: ${r.violations}", r.ok)
        }
    }

    @Test
    fun validLayoutOfThreeWidgetsInDifferentZonesPasses() {
        val r = validate(inTop, inCenter, inBottomLeft)
        assertTrue(r.violations.toString(), r.ok)
        assertTrue(r.violations.isEmpty())
    }

    // ---- forbidden ----

    @Test
    fun overlapWithReservedIndicatorIsRejected() {
        val r = validate(w("icon", 100, 10, 200, 80))
        assertFalse(r.ok)
        assertTrue(Violation.FORBIDDEN_ZONE in r.violations)
    }

    @Test
    fun overlapWithReservedScaleIsRejected() {
        // Окно 200×44 в (537,434): резервная шкала, не скорость (скорость рисует QNX).
        val r = validate(w("econ", 540, 430, 730, 470))
        assertFalse(r.ok)
        assertTrue(Violation.FORBIDDEN_ZONE in r.violations)
    }

    @Test
    fun overlapWithReservedScaleMarginIsRejected() {
        // Сам по себе в allowed-зоне #4 и не задевает шкалу (537..737), но заходит в отступ 16px.
        val r = validate(w("econMargin", 740, 425, 900, 480))
        assertFalse(r.ok)
        assertEquals(listOf(Violation.FORBIDDEN_ZONE), r.violations)
    }

    @Test
    fun overlapWithNavigationMapIsRejected() {
        val r = validate(w("map", 100, 100, 350, 380))
        assertFalse(r.ok)
        assertTrue(Violation.FORBIDDEN_ZONE in r.violations)
    }

    @Test
    fun overlapWithNavigationMapMarginIsRejected() {
        // Карта кончается на y=382, allowed #3 начинается с y=390: задевает только отступ (до y=398).
        val r = validate(w("mapMargin", 100, 392, 400, 470))
        assertFalse(r.ok)
        assertEquals(listOf(Violation.FORBIDDEN_ZONE), r.violations)
    }

    @Test
    fun overlapWithMediaIsRejected() {
        val r = validate(w("media", 940, 130, 1170, 350))
        assertFalse(r.ok)
        assertTrue(Violation.FORBIDDEN_ZONE in r.violations)
    }

    @Test
    fun overlapWithCallIsRejected() {
        val r = validate(w("call", 900, 100, 1200, 400))
        assertFalse(r.ok)
        assertTrue(Violation.FORBIDDEN_ZONE in r.violations)
    }

    @Test
    fun overlapWithCallMarginIsRejected() {
        // Звонок кончается на y=408, allowed #4 начинается с y=410: задевает только отступ (до y=424).
        val r = validate(w("callMargin", 900, 410, 1200, 470))
        assertFalse(r.ok)
        assertEquals(listOf(Violation.FORBIDDEN_ZONE), r.violations)
    }

    @Test
    fun widgetExactlyAtMarginBoundaryPasses() {
        // Отступ от звонка кончается на y=424; top=424 — касание, не пересечение.
        assertTrue(validate(w("edge", 900, 424, 1200, 480)).ok)
    }

    @Test
    fun marginPxIsRespected() {
        // Виджет задевает только отступ от карты: с marginPx=0 проходит, с 16 — нет.
        val widget = w("mapMargin", 100, 392, 400, 470)
        assertTrue(validate(widget, s = spec.copy(marginPx = 0)).ok)
        assertFalse(validate(widget, s = spec.copy(marginPx = 16)).ok)
    }

    // ---- allowed ----

    @Test
    fun widgetExtendingBeyondAllowedZoneIsRejected() {
        // Allowed #1 кончается на x=850, виджет до 860; запретных зон не задевает.
        val r = validate(w("wide", 400, 0, 860, 70))
        assertFalse(r.ok)
        assertEquals(listOf(Violation.NOT_IN_ALLOWED_ZONE), r.violations)
    }

    @Test
    fun widgetSpanningTwoAllowedZonesIsRejected() {
        // Между allowed #1 (до y=80) и #2 (с y=120) есть щель; виджет не помещается ни в одну.
        val r = validate(w("span", 450, 60, 650, 140))
        assertFalse(r.ok)
        assertTrue(Violation.NOT_IN_ALLOWED_ZONE in r.violations)
    }

    // ---- overlap ----

    @Test
    fun overlappingWidgetsAreRejected() {
        val r = validate(w("a", 450, 10, 650, 70), w("b", 600, 10, 800, 70))
        assertFalse(r.ok)
        assertEquals(listOf(Violation.OVERLAP), r.violations)
    }

    @Test
    fun adjacentWidgetsDoNotOverlap() {
        val r = validate(w("a", 450, 10, 640, 70), w("b", 640, 10, 840, 70))
        assertTrue(r.violations.toString(), r.ok)
    }

    // ---- size ----

    @Test
    fun tooNarrowWidgetIsRejected() {
        val r = validate(w("narrow", 450, 10, 500, 70))
        assertFalse(r.ok)
        assertEquals(listOf(Violation.TOO_SMALL), r.violations)
    }

    @Test
    fun tooShortWidgetIsRejected() {
        val r = validate(w("short", 450, 10, 650, 40))
        assertFalse(r.ok)
        assertEquals(listOf(Violation.TOO_SMALL), r.violations)
    }

    @Test
    fun widgetOfExactlyMinimumSizePasses() {
        val r = validate(w("min", 450, 10, 450 + spec.minWidth, 10 + spec.minHeight))
        assertTrue(r.violations.toString(), r.ok)
    }

    // ---- count ----

    @Test
    fun moreThanMaxWidgetsIsRejected() {
        val limited = spec.copy(maxWidgets = 2)
        val r = validate(inTop, inCenter, inBottomLeft, s = limited)
        assertFalse(r.ok)
        assertEquals(listOf(Violation.TOO_MANY), r.violations)
    }

    @Test
    fun exactlyMaxWidgetsPasses() {
        val limited = spec.copy(maxWidgets = 3)
        val r = validate(inTop, inCenter, inBottomLeft, s = limited)
        assertTrue(r.violations.toString(), r.ok)
    }

    // ---- screen bounds ----

    @Test
    fun widgetBeyondRightScreenEdgeIsRejected() {
        val r = validate(w("off", 1200, 425, 1300, 480))
        assertFalse(r.ok)
        assertTrue(Violation.OUT_OF_BOUNDS in r.violations)
    }

    @Test
    fun widgetWithNegativeCoordinatesIsRejected() {
        val r = validate(w("neg", -10, 400, 100, 470))
        assertFalse(r.ok)
        assertTrue(Violation.OUT_OF_BOUNDS in r.violations)
    }

    @Test
    fun widgetBelowScreenBottomIsRejected() {
        val r = validate(w("below", 800, 440, 1200, 500))
        assertFalse(r.ok)
        assertTrue(Violation.OUT_OF_BOUNDS in r.violations)
    }
}
