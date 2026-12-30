package com.evolute.evodeck.ui.home

import com.evolute.evodeck.core.seat.SeatChannelState
import com.evolute.evodeck.core.seat.SeatLevels
import com.evolute.evodeck.core.seat.SeatLevelsRuntime
import com.evolute.evodeck.core.seat.SeatPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Зоны сидений: id свойств, строки демона, статус проверки и уровни после перезапуска. */
class SeatPlaceTest {

    @Test
    fun frontIdsAreVerified() {
        assertEquals("0x2140028d", SeatPlace.DRIVER.heatId)
        assertEquals("0x2140028f", SeatPlace.DRIVER.ventId)
        assertEquals("0x2140028e", SeatPlace.PASSENGER.heatId)
        assertEquals("0x21400290", SeatPlace.PASSENGER.ventId)
        assertTrue(SeatPlace.DRIVER.verified)
        assertTrue(SeatPlace.PASSENGER.verified)
        assertNull(SeatPlace.DRIVER.risk)
    }

    @Test
    fun rearIdsAreVerified() {
        for (p in listOf(SeatPlace.REAR_LEFT, SeatPlace.REAR_RIGHT)) {
            assertTrue("$p проверен на машине", p.verified)
            assertFalse("$p: подпись", "не проверено" in p.title)
            assertNull("$p: риск", p.risk)
        }
        assertEquals("0x214002b4", SeatPlace.REAR_LEFT.heatId)
        assertEquals("0x214002b5", SeatPlace.REAR_RIGHT.heatId)
        assertEquals("0x214002b6", SeatPlace.REAR_LEFT.ventId)
        assertEquals("0x214002b7", SeatPlace.REAR_RIGHT.ventId)
    }

    @Test
    fun daemonLinesClampLevels() {
        assertEquals("s 0x2140028d 0 int 3", SeatPlace.DRIVER.heatLine(3))
        assertEquals("s 0x2140028d 0 int 3", SeatPlace.DRIVER.heatLine(9))
        assertEquals("s 0x21400290 0 int 0", SeatPlace.PASSENGER.ventLine(-1))
        assertEquals("s 0x2140028f 0 int 2", SeatPlace.DRIVER.ventLine(2))
    }

    @Test
    fun placeByWidgetIdAndCopies() {
        fun w(id: String) = HomeWidget(id, WidgetKind.SEAT, "", "", "", null, 0, 0, 2, 2)
        assertEquals(SeatPlace.PASSENGER, SeatPlace.of(w("seat_fr")))
        assertEquals(SeatPlace.REAR_LEFT, SeatPlace.of(w("seat_rl_1700000000")))
        assertEquals(SeatPlace.DRIVER, SeatPlace.of(w("неизвестно")))
    }

    /** После перезапуска уровень неизвестен: любая запись уходит, тап по палочке задаёт уровень. */
    @Test
    fun unknownLevelAlwaysWrites() {
        // Неизвестно: «−» доступна и шлёт 0, даже если локально уже 0.
        assertTrue(SeatLevels.minusEnabled(0, known = false))
        assertEquals(0, SeatLevels.minusTarget(0, known = false))
        assertEquals(0, SeatLevels.minusTarget(2, known = false))
        assertTrue(SeatLevels.shouldSend(0, 0, known = false))
        assertEquals("?", SeatLevels.label(0, known = false))
        // Известно: обычное поведение, без повторной записи того же уровня.
        assertFalse(SeatLevels.minusEnabled(0, known = true))
        assertEquals(1, SeatLevels.minusTarget(2, known = true))
        assertFalse(SeatLevels.shouldSend(2, 2, known = true))
        assertTrue(SeatLevels.shouldSend(1, 2, known = true))
        assertEquals("2", SeatLevels.label(2, known = true))
    }

    /** Палочки без чисел: тап ставит уровень, повторный тап по верхней активной — 0. */
    @Test
    fun barTapSetsLevelAndTopActiveTogglesOff() {
        assertEquals(3, SeatLevels.barTarget(0, known = false, tapped = 3))
        assertEquals(1, SeatLevels.barTarget(2, known = true, tapped = 1))
        assertEquals(2, SeatLevels.barTarget(3, known = true, tapped = 2))
        assertEquals(0, SeatLevels.barTarget(2, known = true, tapped = 2))
        assertEquals(3, SeatLevels.barTarget(3, known = false, tapped = 3))
        // Вне диапазона — зажим в 1…3.
        assertEquals(1, SeatLevels.barTarget(0, known = true, tapped = -5))
        assertEquals(3, SeatLevels.barTarget(0, known = true, tapped = 99))
    }

    /** Состояние зон общее для отдельных карточек и общей карточки 4 сидений. */
    @Test
    fun runtimeSharesStateByZoneAndResets() {
        SeatLevelsRuntime.reset()
        assertEquals(SeatChannelState(), SeatLevelsRuntime.state("DRIVER"))
        val s = SeatChannelState(heat = 2, vent = 0, heatKnown = true, ventKnown = true)
        SeatLevelsRuntime.set("DRIVER", s)
        assertEquals(s, SeatLevelsRuntime.state("DRIVER"))
        assertEquals(SeatChannelState(), SeatLevelsRuntime.state("PASSENGER"))
        SeatLevelsRuntime.update("DRIVER") { it.copy(heat = 0) }
        assertEquals(0, SeatLevelsRuntime.state("DRIVER").heat)
        assertTrue(SeatLevelsRuntime.state("DRIVER").heatKnown)
        SeatLevelsRuntime.reset()
        assertEquals(SeatChannelState(), SeatLevelsRuntime.state("DRIVER"))
    }

    @Test
    fun combinedSeatCardUsesAllFourZonesAndMinSpan() {
        assertEquals(
            listOf("Водитель", "Пассажир", "Заднее левое", "Заднее правое"),
            SeatPlace.entries.map { it.compact }
        )
        val w = HomeWidget("seats", WidgetKind.SEATS, "Сиденья", "", "♨", null, 0, 0, 4, 3)
        assertNull(HomeGrid.resize(listOf(w), w, 2, 2))
        assertNull(HomeGrid.resize(listOf(w), w, 3, 1))
        assertNotNull(HomeGrid.resize(listOf(w), w, 3, 2))
        assertNotNull(HomeGrid.resize(listOf(w), w, 4, 3))
        // На широкой карточке 6×2 помещаются все четыре зоны.
        val wide = HomeGrid.place(emptyList(), w.copy(spanX = 6, spanY = 2))!!
        assertTrue(HomeGrid.fits(wide, emptyList()))
    }

    /** Раскладка общей карточки: 4 в ряд только при ширине > 1,55 высоты, иначе 2×2. */
    @Test
    fun seatsWideThreshold() {
        assertTrue("6×2: длинная полоса", seatsWide(1200f, 330f))
        assertTrue(seatsWide(160f, 100f))
        assertFalse("1,5 — ещё 2×2", seatsWide(150f, 100f))
        assertFalse("квадрат — 2×2", seatsWide(500f, 500f))
        assertFalse("высокая — 2×2", seatsWide(400f, 600f))
    }

    /** Зоны UI и сценариев — одни и те же: ключ состояния и id свойств совпадают. */
    @Test
    fun placesShareZonesWithScenarios() {
        SeatPlace.entries.forEach { p ->
            assertEquals(p.name, p.zone.name)
            assertEquals(p.zone.heatId, p.heatId)
            assertEquals(p.zone.ventId, p.ventId)
            assertEquals(p.zone.verified, p.verified)
        }
    }

    @Test
    fun verifiedTilesAreDescribedForTalkBack() {
        assertEquals("Водитель", seatTileDescription(SeatPlace.DRIVER.compact, SeatPlace.DRIVER.verified))
        assertEquals(
            "Заднее левое",
            seatTileDescription(SeatPlace.REAR_LEFT.compact, SeatPlace.REAR_LEFT.verified)
        )
    }

    @Test
    fun barStateDescription() {
        assertEquals("уровень неизвестен", seatLevelState(2, known = false))
        assertEquals("выключено", seatLevelState(0, known = true))
        assertEquals("уровень 2 из 3", seatLevelState(2, known = true))
    }

    /** Чип пресета сравнивается с тем, что пресет ставит (взаимоисключение). */
    @Test
    fun presetChipActiveUsesExclusiveLevels() {
        val both = SeatPreset("Старый", 2, 2)
        assertTrue(SeatLevels.presetActive(both, heat = 2, vent = 0))
        assertFalse(SeatLevels.presetActive(both, heat = 2, vent = 2))
        assertTrue(SeatLevels.presetActive(SeatPreset("Вент", 0, 3), heat = 0, vent = 3))
        assertFalse(SeatLevels.presetActive(SeatPreset("Выкл", 0, 0), heat = 1, vent = 0))
    }
}
