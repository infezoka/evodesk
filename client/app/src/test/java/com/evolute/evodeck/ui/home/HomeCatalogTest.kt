package com.evolute.evodeck.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Каталог «Добавить виджет». */
class HomeCatalogTest {

    private val comfort = HomeCatalog.templates.first { it.kind == WidgetKind.SEATS }

    private fun card(id: String, kind: WidgetKind, col: Int = 0, row: Int = 0, sx: Int = 3, sy: Int = 2) =
        HomeWidget(id, kind, id, "", "A", null, col, row, sx, sy)

    @Test
    fun comfortIsOneVisibleTemplate() {
        assertEquals(1, HomeCatalog.templates.count { it.kind == WidgetKind.SEATS })
        assertEquals("seats", comfort.id)
        assertEquals("Комфорт", comfort.title)
        assertTrue(comfort.subtitle.contains("руля") && comfort.subtitle.contains("4 сидений"))
        // Лента шириной 1344 dp показывает 5 плиток по 230 dp целиком.
        assertTrue(HomeCatalog.templates.indexOf(comfort) < 5)
    }

    @Test
    fun templatesHaveUniqueIdsAndFitMinSpan() {
        val t = HomeCatalog.templates
        assertEquals(22, t.size)
        assertEquals(t.size, t.map { it.id }.toSet().size)
        t.forEach {
            val (mx, my) = HomeGrid.minSpan(it.kind)
            assertTrue(it.id, it.spanX >= mx && it.spanY >= my)
        }
    }

    @Test
    fun comfortNotOfferedTwice() {
        assertFalse(HomeCatalog.alreadyPlaced(emptyList(), comfort))
        assertFalse("одиночное сиденье не мешает",
            HomeCatalog.alreadyPlaced(listOf(card("seat_fl", WidgetKind.SEAT)), comfort))
        // id "seats", копия и бывшая «Обогрев руля» (тип WHEEL_HEAT читается как SEATS).
        val legacy = HomeLayoutParse.kindOf("WHEEL_HEAT")!!
        listOf(card("seats", WidgetKind.SEATS), card("seats_17", WidgetKind.SEATS), card("wheel_heat", legacy)).forEach {
            assertTrue(it.id, HomeCatalog.alreadyPlaced(listOf(it), comfort))
        }
        // Остальные шаблоны ставятся повторно, как раньше.
        val car = HomeCatalog.templates.first { it.id == "car" }
        assertFalse(HomeCatalog.alreadyPlaced(listOf(card("car", WidgetKind.STATUS)), car))
    }

    @Test
    fun comfortPlacedWithStableIdAndSurvivesMigration() {
        val placed = HomeGrid.place(emptyList(), comfort)!!
        assertEquals("seats", placed.id)
        assertEquals(4 to 3, placed.spanX to placed.spanY)
        assertEquals(listOf(placed), HomeLayoutParse.migrateComfort(listOf(placed)))
    }

    @Test
    fun comfortShrinksToFreeSpace() {
        // Свободны только 3×2 справа внизу.
        val busy = listOf(card("a", WidgetKind.APP, 0, 0, 12, 4), card("b", WidgetKind.APP, 0, 4, 9, 2))
        val placed = HomeGrid.place(busy, comfort)!!
        assertEquals(listOf(9, 4, 3, 2), listOf(placed.col, placed.row, placed.spanX, placed.spanY))
        assertNull(HomeGrid.place(busy + placed, comfort))
    }

    @Test
    fun secondCardOfSameTemplateDoesNotCoverFirst() {
        val car = HomeCatalog.templates.first { it.id == "car" }
        val first = HomeGrid.place(emptyList(), car)!!
        val second = HomeGrid.place(listOf(first), car)!!
        assertTrue(second.id.startsWith("car_"))
        assertFalse(HomeGrid.overlaps(first, second))
    }
}
