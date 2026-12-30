package com.evolute.evodeck.core

import com.evolute.evodeck.core.SystemSounds.Kind
import com.evolute.evodeck.core.SystemSounds.Row
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ответы в тестах составлены по формату EvoAudio, это не запись с машины. */
class SystemSoundsTest {

    private val full = """
        AUDIO_OK list
        GROUP id=0 cur=40 min=0 max=100 usages=1,14
        GROUP id=1 cur=60 min=0 max=100 usages=5,4,13
        GROUP id=2 cur=50 min=0 max=100 usages=6
        GROUP id=3 cur=70 min=0 max=100 usages=1001,1002
        LISTERR group 4 java.lang.IllegalStateException: x
        CTRL id=5 cur=1 min=0 max=2 type=3 flags=3 name=Chime_Volume
        CTRL id=6 cur=1 min=0 max=1 type=1 flags=1 name=Touch_Sound
        CTRL id=7 cur=0 min=0 max=1 type=1 flags=1 name=Unlock_Sound
        CTRL id=8 cur=3 min=0 max=5 type=0 flags=1 name=Other
    """.trimIndent()

    private fun rows(out: String = full) = SystemSounds.rows(SystemSounds.parseList(out)!!)
    private fun row(key: String, out: String = full) = rows(out).first { it.key == key }

    @Test
    fun parsesGroupsControlsAndErrors() {
        val s = SystemSounds.parseList(full)!!
        assertEquals(4, s.groups.size)
        assertEquals(SystemSounds.Group(1, 60, 0, 100, listOf(5, 4, 13)), s.groups[1])
        assertEquals(4, s.controls.size)
        assertEquals("Chime_Volume", s.controls[0].name)
        assertEquals(listOf("group 4 java.lang.IllegalStateException: x"), s.errors)
    }

    @Test
    fun notAListIsNull() {
        assertNull(SystemSounds.parseList(null))
        assertNull(SystemSounds.parseList(""))
        assertNull(SystemSounds.parseList("APPLY_FAIL evo-audio AUDIO_FAIL usage: chime get"))
        assertNull(SystemSounds.parseList("AUDIO_OK notify=60 min=0 max=100"))
    }

    @Test
    fun brokenLinesAreSkipped() {
        val s = SystemSounds.parseList(
            "AUDIO_OK list\nGROUP id=1 cur=x min=0 max=100 usages=5\nGROUP id=2 cur=1\n" +
                "GROUP id=3 cur=0 min=0 max=0 usages=4\nCTRL id=5 cur=1\nмусор"
        )!!
        assertTrue(s.groups.isEmpty())
        assertTrue(s.controls.isEmpty())
    }

    @Test
    fun sharedGroupIsOneRowWithNote() {
        val keys = rows().map { it.key }
        assertEquals(keys.distinct(), keys)
        assertFalse("будильник — та же ручка, что и уведомления", "alarm" in keys)
        assertEquals("Вместе с: будильник, звуки интерфейса", row("notify").note)
        assertFalse("safety" in keys)
        assertEquals("Вместе с: сигналы безопасности", row("vehicle").note)
        assertNull(row("ring").note)
    }

    @Test
    fun groupSharedWithMediaIsNotAdjustable() {
        val r = row("notify", "AUDIO_OK list\nGROUP id=0 cur=40 min=0 max=100 usages=1,5")
        assertFalse(r.available)
        assertEquals("громкость общая с музыкой", r.reason)
    }

    @Test
    fun missingThingsAreShownUnavailableAndLast() {
        val r = rows("AUDIO_OK list\nGROUP id=1 cur=60 min=0 max=100 usages=6")
        assertEquals("ring", r.first().key)
        assertTrue(r.drop(1).none { it.available })
        assertNotNull(r.first { it.key == "chime" }.reason)
        assertNotNull(r.first { it.key == "touch" }.reason)
        assertNull(SystemSounds.next(r.first { it.key == "chime" }, +1))
    }

    @Test
    fun switchOfOtherTypeIsNotOffered() {
        assertTrue(row("touch").available)
        assertTrue(row("unlock").available)
        assertEquals("в прошивке по-другому", row("lock").reason)
    }

    @Test
    fun stepsStayInRangeAndSnapToGrid() {
        fun r(v: Int) = Row("notify", "", Kind.LEVEL, v, 0, 100)
        assertEquals(70, SystemSounds.next(r(60), +1))
        assertEquals(50, SystemSounds.next(r(60), -1))
        assertEquals(70, SystemSounds.next(r(65), +1))
        assertEquals(60, SystemSounds.next(r(65), -1))
        assertEquals(100, SystemSounds.next(r(95), +1))
        assertNull(SystemSounds.next(r(100), +1))
        assertNull(SystemSounds.next(r(0), -1))
        val small = Row("alarm", "", Kind.LEVEL, 39, 0, 40)
        assertEquals(4, SystemSounds.step(small))
        assertEquals(40, SystemSounds.next(small, +1))
        assertEquals("39 из 40", SystemSounds.label(small))
    }

    @Test
    fun safetySoundsAreNotTurnedToSilence() {
        val v = row("vehicle")
        assertEquals(SystemSounds.SAFETY_FLOOR, v.min)
        assertNull(SystemSounds.next(v.copy(value = 10), -1))
        // Уже ниже — «−» не должен делать громче, «+» поднимает.
        assertNull(SystemSounds.next(v.copy(value = 0), -1))
        assertEquals(10, SystemSounds.next(v.copy(value = 0), +1))
        // Уведомления в одной группе с сигналами безопасности — предел тот же.
        assertEquals(10, row("notify", "AUDIO_OK list\nGROUP id=1 cur=60 min=0 max=100 usages=5,1001").min)
    }

    @Test
    fun chimeLevels() {
        val c = row("chime")
        assertEquals("Средне", SystemSounds.label(c))
        assertEquals(2, SystemSounds.next(c, +1))
        assertEquals(0, SystemSounds.next(c, -1))
        assertNull(SystemSounds.next(c.copy(value = 0), -1))
        assertEquals("3 из 4", SystemSounds.label(c.copy(value = 3, max = 4)))
        assertEquals("Вкл", SystemSounds.label(row("touch")))
        assertEquals("Выкл", SystemSounds.label(row("unlock")))
    }

    @Test
    fun writeIsConfirmedOnlyByReadBack() {
        val ok = SystemSounds.written("AUDIO_OK ring=30 min=0 max=100 group=2", "ring", 30)
        assertTrue(ok.ok)
        val other = SystemSounds.written("AUDIO_OK ring=60 min=0 max=100 group=2", "ring", 30)
        assertEquals(60, other.value)
        assertEquals("прошивка оставила 60", other.error)
        val fail = SystemSounds.written(
            "APPLY_FAIL evo-audio AUDIO_FAIL java.lang.IllegalStateException: group 0 is shared with media", "ring", 30
        )
        assertNull(fail.value)
        assertEquals("громкость общая с музыкой", fail.error)
        assertFalse(SystemSounds.written("AUDIO_OK lock=1 min=0 max=1", "unlock", 1).ok)
        assertFalse(SystemSounds.written(null, "ring", 30).ok)
    }

    @Test
    fun diagnosticReplies() {
        assertEquals(
            SystemSounds.Probe(1000, 7, 2, 1, 3),
            SystemSounds.parseProbe("AUDIO_OK usage=1000 group=7 cur=2 min=1 max=3")
        )
        assertEquals(SystemSounds.Probe(null, 8, 70, 0, 100), SystemSounds.parseProbe("AUDIO_OK group=8 cur=70 min=0 max=100"))
        assertNull(SystemSounds.parseProbe("AUDIO_OK group=8 cur=70"))
        assertNull(SystemSounds.parseProbe("AUDIO_OK usage=x group=8 cur=70 min=0 max=100"))
        assertNull(SystemSounds.parseProbe("AUDIO_OK ring=30 min=0 max=100 group=3"))
        assertNull(SystemSounds.parseProbe("AUDIO_OK list\nGROUP id=8 cur=70 min=0 max=100 usages=1024"))
        for (e in listOf("AUDIO_FAIL no group for usage 1001", "AUDIO_FAIL no group 9")) {
            assertNull(SystemSounds.parseProbe("APPLY_FAIL evo-audio $e"))
            assertEquals("в прошивке нет отдельной группы", SystemSounds.failure("APPLY_FAIL evo-audio $e"))
        }
        assertEquals(
            "значение вне диапазона",
            SystemSounds.failure("APPLY_FAIL evo-audio AUDIO_FAIL java.lang.IllegalArgumentException: value 0 out of 1..3")
        )
    }

    @Test
    fun oldRepliesStillParse() {
        assertEquals(60, VolumeBridge.parseValue("AUDIO_OK notify=60 min=0 max=100", "notify"))
        assertEquals(1, VolumeBridge.parseValue("AUDIO_OK chime=1 min=0 max=2", "chime"))
        assertNull(VolumeBridge.parseValue("AUDIO_FAIL java.lang.IllegalStateException: no group", "notify"))
    }
}
