package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.layout.ZoneValidator
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterArrangeTest {

    private val spec = LayoutSpec.CLUSTER
    private fun w(id: String, r: Zone, kind: Kind = Kind.POWER, scale: Float = 1f) = ClusterWidget(id, kind, r, scale = scale)
    private fun assertClean(list: List<ClusterWidget>) {
        for (i in list.indices) for (j in i + 1 until list.size) {
            assertFalse("${list[i].id}/${list[j].id}", list[i].rect.intersects(list[j].rect))
        }
        assertTrue(ZoneValidator.validate(spec, list.map { it.placement() }).ok)
    }

    @Test
    fun cellsAvoidStockZonesAndEachOther() {
        val car = Zone(520, 120, 760, 400)
        for (c in ClusterArrange.CELLS) {
            assertTrue("$c", Zone(0, 0, 1280, 480).contains(c))
            assertTrue("$c", spec.stockZones.none { it.intersects(c) } && !c.intersects(car))
            assertTrue("$c на сетке", listOf(c.left, c.top, c.right, c.bottom).all { it % ClusterArrange.GRID == 0 })
        }
        assertEquals(ClusterArrange.CELLS.size, ClusterArrange.CELLS.toSet().size)
        assertClean(ClusterArrange.CELLS.take(spec.maxWidgets).mapIndexed { i, z -> w("$i", z) })
        assertTrue("хватает на полный набор", ClusterArrange.CELLS.size >= spec.maxWidgets)
    }

    @Test
    fun cellsAreMirroredAroundTheScreenCentre() {
        fun mirror(z: Zone) = Zone(1280 - z.right, z.top, 1280 - z.left, z.bottom)
        assertEquals(ClusterArrange.RIGHT, ClusterArrange.LEFT.map(::mirror))
    }

    @Test
    fun allPutsElevenIntoCleanRows() {
        val messy = (0 until 11).map { i -> w("w$i", Zone(30 + i * 37, 10 + i * 31, 150 + i * 37, 70 + i * 31), Kind.values()[i], 1.3f) }
        val out = ClusterArrange.all(messy)!!
        assertEquals("порядок и состав прежние", messy.map { it.id }, out.map { it.id })
        assertEquals(messy.map { it.kind }, out.map { it.kind })
        assertTrue(out.all { it.scale == 1f })
        assertClean(out)
        val (l, r) = out.partition { it.rect.left < 640 }
        assertTrue("стороны ровные: ${l.size}/${r.size}", kotlin.math.abs(l.size - r.size) <= 1)
    }

    @Test
    fun allKeepsSidesAndVerticalOrder() {
        val out = ClusterArrange.all(
            listOf(w("low", Zone(380, 300, 500, 360)), w("top", Zone(390, 100, 510, 160)), w("right", Zone(800, 200, 920, 260)))
        )!!.associate { it.id to it.rect }
        assertEquals(ClusterArrange.LEFT[0], out["top"])
        assertEquals(ClusterArrange.LEFT[1], out["low"])
        assertEquals(ClusterArrange.RIGHT[0], out["right"])
        // Повторное нажатие ничего не двигает.
        val again = ClusterArrange.all(ClusterLayoutStore.defaults)!!
        assertEquals(ClusterLayoutStore.defaults, again)
    }

    @Test
    fun hiddenWidgetKeepsItsPlace() {
        val out = ClusterArrange.all(ClusterLayoutStore.defaults.map { it.copy(enabled = it.id != "power") })!!
        assertFalse(out.first { it.id == "power" }.enabled)
        assertClean(out)
    }

    @Test
    fun oneMovesOnlySelected() {
        val list = ClusterLayoutStore.defaults + w("x", Zone(560, 200, 680, 260))
        val out = ClusterArrange.one(list, "x", 0.85f)!!
        assertEquals(list.dropLast(1), out.dropLast(1))
        assertTrue(out.last().rect in ClusterArrange.CELLS)
        assertClean(out)
    }

    @Test
    fun oneReportsWhenNothingIsFree() {
        val cover = listOf(w("a", Zone(0, 90, 640, 480)), w("b", Zone(640, 90, 1280, 480)), w("x", Zone(600, 0, 720, 60)))
        assertNull(ClusterArrange.one(cover, "x", 1f))
        // Увеличенный сосед занимает больше базового прямоугольника.
        val big = listOf(w("big", Zone(400, 210, 520, 270), scale = 1.5f), w("x", Zone(400, 0, 520, 60)))
        assertTrue(ClusterArrange.one(big, "x", 1f)!!.last().rect != ClusterArrange.LEFT[1])
    }

    @Test
    fun newWidgetsFillFreeCellsWithoutOverlap() {
        var list = emptyList<ClusterWidget>()
        repeat(spec.maxWidgets) { list = list + w("n$it", ClusterArrange.slotFor(list, 0.85f)) }
        assertClean(list)
        assertTrue(list.all { it.rect in ClusterArrange.CELLS })
    }

    @Test
    fun fitGrowsOnlyWhenUnreadable() {
        val gear = Zone(600, 200, 680, 248)
        val e = ClusterArrange.fit(Kind.ENERGY, gear, 0.85f)
        assertTrue(ClusterArrange.readable(w("e", e, Kind.ENERGY), 0.85f))
        assertTrue(e.contains(gear))
        val ok = ClusterArrange.LEFT[0]
        assertSame(ok, ClusterArrange.fit(Kind.ENERGY, ok, 0.85f))
        val corner = ClusterArrange.fit(Kind.ENERGY, Zone(1200, 432, 1280, 480), 0.85f)
        assertTrue(Zone(0, 0, 1280, 480).contains(corner))
    }

    @Test
    fun snapAlignsEdgesCentresAndGaps() {
        val a = Zone(400, 96, 520, 184)
        val b = Zone(400, 192, 520, 280)
        // Край к краю.
        assertEquals(-3, ClusterArrange.snap(Zone(403, 300, 523, 388), listOf(a)).dx)
        // Равный отступ в столбце: 8 px, как между a и b.
        val s = ClusterArrange.snap(Zone(400, 291, 520, 379), listOf(a, b))
        assertEquals(-3, s.dy)
        assertEquals(ClusterArrange.Guide(false, 288, gap = true), s.guides.single { !it.vertical })
        // Середина экрана.
        assertEquals(ClusterArrange.Guide(true, 640), ClusterArrange.snap(Zone(584, 20, 700, 60), emptyList()).guides.single())
        // Далеко — не притягивает.
        assertEquals(ClusterArrange.Snap(0, 0, emptyList()), ClusterArrange.snap(Zone(900, 20, 1000, 60), listOf(a)))
    }

    @Test
    fun snapPutsCardExactlyBetweenNeighbours() {
        val row = listOf(Zone(100, 0, 200, 50), Zone(400, 0, 500, 50))
        val s = ClusterArrange.snap(Zone(254, 0, 354, 50), row)
        assertEquals(-4, s.dx)
    }
}
