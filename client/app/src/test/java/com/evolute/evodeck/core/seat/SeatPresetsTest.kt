package com.evolute.evodeck.core.seat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Пресеты сидений: встроенные, , лимит и кодек SharedPreferences. */
class SeatPresetsTest {

    @Test
    fun builtInPresetsAreTheThreeCardButtons() {
        assertEquals(
            listOf("Тепло 2", "Вентиляция 2", "Выкл"),
            SeatPresets.builtIn.map { it.name }
        )
        assertEquals(SeatPreset("Тепло 2", 2, 0), SeatPresets.builtIn[0])
        assertEquals(SeatPreset("Вентиляция 2", 0, 2), SeatPresets.builtIn[1])
        assertEquals(SeatPreset("Выкл", 0, 0), SeatPresets.builtIn[2])
        assertTrue(SeatPresets.isBuiltIn(" выкл "))
        assertFalse(SeatPresets.isBuiltIn("Мой пресет"))
    }

    @Test
    fun roundTripKeepsNamesAndLevels() {
        val list = listOf(
            SeatPreset("Мой тёплый", 3, 0),
            SeatPreset("Прохлада", 0, 3),
            SeatPreset("Тепло, мягко", 1, 1),
            SeatPreset("a=b:c", 2, 2)
        )
        val decoded = SeatPresets.decode(SeatPresets.encode(list))
        assertEquals(list, decoded)
    }

    @Test
    fun decodeIgnoresBrokenAndEmptyStorage() {
        assertEquals(emptyList<SeatPreset>(), SeatPresets.decode(null))
        assertEquals(emptyList<SeatPreset>(), SeatPresets.decode(""))
        assertEquals(emptyList<SeatPreset>(), SeatPresets.decode("не properties"))
        // Строка без уровней, с нечисловым уровнем и без имени — пропускаются.
        assertEquals(emptyList<SeatPreset>(), SeatPresets.decode("p1=мусор\np2=x,1,Имя\np3=1,2,"))
        // Колонка с индексом вне лимита тоже не читается.
        assertEquals(emptyList<SeatPreset>(), SeatPresets.decode("p${SeatPresets.MAX + 1}=1,2,Лишний"))
    }

    @Test
    fun encodeClampsLevelsAndCapsList() {
        val many = (1..(SeatPresets.MAX + 3)).map { SeatPreset("P$it", 9, -4) }
        val decoded = SeatPresets.decode(SeatPresets.encode(many))
        assertEquals(SeatPresets.MAX, decoded.size)
        assertTrue(decoded.all { it.heat == SeatPresets.MAX_LEVEL && it.vent == 0 })
    }

    @Test
    fun addAppendsAndReplacesByName() {
        val first = SeatPresets.add(emptyList(), SeatPreset("  Мой   пресет ", 2, 1))!!
        assertEquals(listOf(SeatPreset("Мой пресет", 2, 1)), first)
        // То же имя — обновляем на месте, без дубля.
        val updated = SeatPresets.add(first, SeatPreset("мой пресет", 0, 3))!!
        assertEquals(1, updated.size)
        assertEquals(SeatPreset("мой пресет", 0, 3), updated.single())
    }

    @Test
    fun addRejectsBlankBuiltInAndOverflow() {
        assertNull(SeatPresets.add(emptyList(), SeatPreset("   ", 1, 1)))
        assertNull(SeatPresets.add(emptyList(), SeatPreset("Выкл", 1, 1)))
        var list = emptyList<SeatPreset>()
        for (i in 1..SeatPresets.MAX) {
            list = SeatPresets.add(list, SeatPreset("Пресет $i", 1, 1))!!
        }
        assertEquals(SeatPresets.MAX, list.size)
        // Девятый не добавляется, но обновление существующего проходит.
        assertNull(SeatPresets.add(list, SeatPreset("Пресет 9", 1, 1)))
        assertEquals(SeatPresets.MAX, SeatPresets.add(list, SeatPreset("Пресет 1", 3, 3))!!.size)
    }

    @Test
    fun removeOnlyCustomPresets() {
        val list = listOf(SeatPreset("Пресет", 1, 2), SeatPreset("Второй", 0, 1))
        assertEquals(listOf(SeatPreset("Второй", 0, 1)), SeatPresets.remove(list, " пресет "))
        // Встроенные не удаляются: карточка всегда показывает три базовых пресета.
        assertEquals(list, SeatPresets.remove(list, "Выкл"))
        assertEquals(list, SeatPresets.remove(list, ""))
    }

    @Test
    fun presetMatchesShownLevels() {
        assertTrue(SeatPreset("Тепло 2", 2, 0).matches(2, 0))
        assertFalse(SeatPreset("Тепло 2", 2, 0).matches(2, 1))
        assertTrue(SeatPreset("Выкл", 0, 0).matches(0, 0))
    }

    @Test
    fun normalizeNameTrimsAndLimits() {
        assertEquals("Мой пресет", SeatPresets.normalizeName("  Мой   пресет  "))
        assertEquals(SeatPresets.NAME_MAX, SeatPresets.normalizeName("x".repeat(100)).length)
    }
}
