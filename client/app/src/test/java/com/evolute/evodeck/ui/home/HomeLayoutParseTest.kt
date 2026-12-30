package com.evolute.evodeck.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Построчный разбор раскладки: битый элемент не обнуляет всю раскладку. */
class HomeLayoutParseTest {

    private fun w(id: String, kind: WidgetKind = WidgetKind.APP) =
        HomeWidget(id, kind, id, "", "A", null, 0, 0, 2, 2)

    private val defaults = listOf(w("default"))

    @Test
    fun kindOfKnownAndUnknown() {
        assertEquals(WidgetKind.BRAKE, HomeLayoutParse.kindOf("BRAKE"))
        assertEquals(WidgetKind.APP, HomeLayoutParse.kindOf("APP"))
        assertNull(HomeLayoutParse.kindOf("FUTURE_WIDGET"))
        assertNull(HomeLayoutParse.kindOf("brake"))
        assertNull(HomeLayoutParse.kindOf(""))
        assertNull(HomeLayoutParse.kindOf(null))
    }

    @Test
    fun unknownKindSkipsOnlyThatWidget() {
        val stored = listOf("APP" to "a", "FUTURE_WIDGET" to "x", "BRAKE" to "brake")
        val out = HomeLayoutParse.items(stored.size, defaults) { i ->
            val (kindName, id) = stored[i]
            val kind = HomeLayoutParse.kindOf(kindName) ?: return@items null
            w(id, kind)
        }
        assertEquals(listOf("a", "brake"), out.map { it.id })
    }

    @Test
    fun brokenItemSkippedNotWholeLayout() {
        val out = HomeLayoutParse.items(3, defaults) { i ->
            if (i == 1) throw IllegalStateException("битый JSON-элемент")
            w("w$i")
        }
        assertEquals(listOf("w0", "w2"), out.map { it.id })
    }

    @Test
    fun legacyWheelHeatKindMapsToSeats() {
        assertEquals(WidgetKind.SEATS, HomeLayoutParse.kindOf("WHEEL_HEAT"))
        assertEquals(WidgetKind.SEATS, HomeLayoutParse.kindOf("SEATS"))
    }

    private fun seats(id: String, title: String = "Сиденья", col: Int = 0, row: Int = 0, sx: Int = 4, sy: Int = 3) =
        HomeWidget(id, WidgetKind.SEATS, title, "", "♨", null, col, row, sx, sy)

    @Test
    fun wheelHeatAloneBecomesComfortCardInPlace() {
        // kindOf уже превратил WHEEL_HEAT в SEATS; id и заголовок — старые.
        val legacy = seats("wheel_heat", "Обогрев руля", col = 6, row = 2, sx = 3, sy = 2)
        val out = HomeLayoutParse.migrateComfort(listOf(w("a"), legacy))
        assertEquals(listOf("a", "seats"), out.map { it.id })
        val c = out[1]
        assertEquals(WidgetKind.SEATS, c.kind)
        assertEquals(HomeLayoutParse.COMFORT_TITLE, c.title)
        assertEquals(listOf(6, 2, 3, 2), listOf(c.col, c.row, c.spanX, c.spanY))
        // Размер бывшей карточки руля проходит минимум объединённой.
        val min = HomeGrid.minSpan(WidgetKind.SEATS)
        assertTrue(c.spanX >= min.first && c.spanY >= min.second)
    }

    @Test
    fun wheelHeatDroppedWhenSeatsCardExists() {
        val out = HomeLayoutParse.migrateComfort(
            listOf(seats("seats"), seats("wheel_heat", "Обогрев руля"), seats("wheel_heat_123", "Обогрев руля"))
        )
        assertEquals(listOf("seats"), out.map { it.id })
        assertEquals(HomeLayoutParse.COMFORT_TITLE, out[0].title)
    }

    @Test
    fun onlyFirstWheelHeatCopyKept() {
        val out = HomeLayoutParse.migrateComfort(
            listOf(seats("wheel_heat_1", "Обогрев руля"), seats("wheel_heat_2", "Обогрев руля"))
        )
        assertEquals(listOf("seats"), out.map { it.id })
    }

    @Test
    fun customSeatsTitleKeptAndNoChangeReturnsSameList() {
        val custom = listOf(seats("seats", "Мой салон"), w("a"))
        assertSame(custom, HomeLayoutParse.migrateComfort(custom))
        val migrated = HomeLayoutParse.migrateComfort(listOf(seats("seats")))
        // Повторная миграция ничего не меняет (раскладка не пересохраняется каждый раз).
        assertSame(migrated, HomeLayoutParse.migrateComfort(migrated))
    }

    @Test
    fun singleSeatCardsUntouched() {
        val seat = HomeWidget("seat_fl", WidgetKind.SEAT, "Сиденья", "", "♨", null, 0, 0, 4, 2)
        val list = listOf(seat)
        assertSame(list, HomeLayoutParse.migrateComfort(list))
        assertFalse(HomeLayoutParse.isLegacyWheelHeat("seats"))
        assertTrue(HomeLayoutParse.isLegacyWheelHeat("wheel_heat"))
        assertTrue(HomeLayoutParse.isLegacyWheelHeat("wheel_heat_17000"))
    }

    @Test
    fun allBrokenOrEmptyFallsBackToDefault() {
        assertEquals(defaults, HomeLayoutParse.items(2, defaults) { null })
        assertEquals(defaults, HomeLayoutParse.items(0, defaults) { w("never") })
        assertEquals(defaults, HomeLayoutParse.items(-1, defaults) { w("never") })
    }
}
