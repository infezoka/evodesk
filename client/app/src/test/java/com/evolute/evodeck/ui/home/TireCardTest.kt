package com.evolute.evodeck.ui.home

import com.evolute.evodeck.core.tires.Tire
import com.evolute.evodeck.core.tires.Wheel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Карточка шин на главном экране. */
class TireCardTest {

    private val raw = Wheel.entries.flatMap { listOf(it.pressureId to 2.2, it.tempId to 4.0, it.statusId to 1.0) }.toMap() +
        mapOf(Wheel.LF.pressureId to 2.25, Wheel.RR.statusId to 7.0, Wheel.RR.pressureId to 1.7)

    @Test
    fun liveDataIsShownPerWheel() {
        val s = TireCard.of(raw, 0L)
        assertEquals(listOf("2.25", "2.2", "2.2", "1.7"), Wheel.entries.map { s[it].pressureNumber })
        assertEquals(listOf("+4 °C", "+4 °C", "+4 °C", "низкое давление"), Wheel.entries.map { TireCard.note(s[it]) })
    }

    /** Поток встал, а число осталось бы — водитель принял бы его за нынешнее. */
    @Test
    fun staleOrMissingStreamShowsNoNumbers() {
        assertEquals("2.25", TireCard.of(raw, TireCard.STALE_MS)[Wheel.LF].pressureNumber)
        for (age in listOf(null, TireCard.STALE_MS + 1)) {
            val s = TireCard.of(raw, age)
            for (w in Wheel.entries) {
                assertNull(s[w].pressureNumber)
                assertEquals("—", TireCard.note(s[w]))
            }
        }
    }

    @Test
    fun sensorFaultIsNotHidden() {
        val t = Tire(2.2, 5, 2)
        assertNull(t.pressureNumber)
        assertEquals("неисправность датчика", TireCard.note(t))
        assertEquals("неизвестный статус не выдаём за слова", "+5 °C", TireCard.note(Tire(2.2, 5, null)))
    }

    @Test
    fun wheelsAreNamedForScreenReader() {
        val said = TireCard.spoken("Шины", TireCard.of(raw, 0L))
        assertTrue(said, said.startsWith("Шины: переднее левое 2.25 бар, +4 °C, переднее правое 2.2 бар"))
    }

    /** 2×2, 3×2, 6×3 и крупный системный шрифт: «2.25 бар» входит по ширине, две строки — по высоте. */
    @Test
    fun numbersFitEveryCardSize() {
        for ((w, h) in listOf(200f to 200f, 230f to 230f, 350f to 230f, 710f to 350f)) for (fs in listOf(1f, 1.3f)) {
            val s = CardScale.of(w, h)
            val cell = (w - s.pad * 2 - s.gap) / 2
            val row = (h - s.pad * 2 - s.iconTileDp - s.gap * 0.5f) / 2
            val n = TireCard.numberSp(s, cell, row, fs)
            assertTrue("$w×$h ×$fs: $n sp", n >= if (fs > 1f) CardScale.MIN_TEXT_SP else 18f)
            // «2.25» — около 2,2 кегля, «бар» — около 1,8 и отступ 4 dp.
            assertTrue("$w×$h ×$fs ширина", (n * 2.2f + s.labelSp * 1.8f) * fs + 4f <= cell + 1f)
            assertTrue("$w×$h ×$fs высота", (n + s.labelSp) * 1.35f * fs <= row + 0.1f)
        }
    }

    @Test
    fun cardIsInCatalogAndSurvivesStorage() {
        val t = HomeCatalog.templates.single { it.kind == WidgetKind.TIRES }
        assertEquals("tires", t.id)
        assertEquals(WidgetKind.TIRES, HomeLayoutParse.kindOf("TIRES"))
        val placed = HomeGrid.place(emptyList(), t)!!
        assertEquals(3 to 2, placed.spanX to placed.spanY)
    }
}
