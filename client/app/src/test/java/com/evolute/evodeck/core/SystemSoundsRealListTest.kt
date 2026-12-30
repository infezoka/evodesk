package com.evolute.evodeck.core

import com.evolute.evodeck.core.SystemSounds.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Настоящий ответ машины: `evo-audio-apply.sh list`, 1.108/vc109, 23.12.2026. */
class SystemSoundsRealListTest {

    private val out = """
        AUDIO_OK list
        GROUP id=0 cur=12 min=0 max=100 usages=1,1023,1012,1018,1022,0,1,14
        GROUP id=1 cur=25 min=0 max=100 usages=1016,12,1020
        GROUP id=2 cur=32 min=0 max=100 usages=17,1013,1017,11,16,1019
        GROUP id=3 cur=25 min=0 max=100 usages=1015,6
        GROUP id=4 cur=74 min=1 max=100 usages=1011,1009,1014,2,3
        GROUP id=5 cur=60 min=0 max=100 usages=4,5,7,8,9,10
        GROUP id=6 cur=3 min=1 max=3 usages=1025,1004,1026,1005,1010,1006,1007,1008,1021,13
        GROUP id=7 cur=2 min=1 max=3 usages=1000,1003
        GROUP id=8 cur=70 min=0 max=100 usages=1024
        CTRL id=0 cur=1 min=0 max=0 type=1 flags=3 name=Vsc_state
        CTRL id=1 cur=0 min=0 max=0 type=1 flags=2 name=ESE_state
        CTRL id=2 cur=0 min=5 max=0 type=3 flags=3 name=ESE_Mode
        CTRL id=3 cur=1 min=3 max=0 type=3 flags=3 name=ESE_Volume
        CTRL id=4 cur=0 min=3 max=0 type=3 flags=3 name=Headrest_Mode
        CTRL id=5 cur=0 min=0 max=2 type=0 flags=3 name=Chime_Volume
        CTRL id=6 cur=0 min=0 max=0 type=1 flags=3 name=TouchSound_state
        CTRL id=7 cur=0 min=0 max=0 type=1 flags=3 name=Vehicle_Unlock_Sound
        CTRL id=8 cur=1 min=0 max=0 type=1 flags=3 name=Vehicle_Lock_Sound
        CTRL id=9 cur=0 min=0 max=6 type=3 flags=2 name=AVAS_Mode
        CTRL id=10 cur=0 min=0 max=0 type=1 flags=2 name=KTV_Mode_State
        CTRL id=11 cur=1 min=2 max=0 type=3 flags=2 name=Power_Mode
        CTRL id=12 cur=0 min=0 max=0 type=1 flags=0 name=Reverse_Gear_State
        CTRL id=13 cur=0 min=0 max=0 type=1 flags=0 name=OMS_State
        CTRL id=14 cur=0 min=0 max=0 type=1 flags=0 name=AVM_State
        CTRL id=15 cur=1 min=0 max=0 type=1 flags=3 name=MIC_State
        CTRL id=16 cur=0 min=0 max=0 type=1 flags=2 name=OMP_State
        CTRL id=17 cur=0 min=0 max=0 type=1 flags=2 name=Global_Mute_State
        CTRL id=18 cur=0 min=3 max=0 type=3 flags=2 name=Load_Level
        CTRL id=19 cur=0 min=0 max=0 type=1 flags=2 name=LOAD_DUMP_LEVEL1_State
        CTRL id=20 cur=0 min=0 max=0 type=1 flags=2 name=LOAD_DUMP_LEVEL2_State
        CTRL id=21 cur=1 min=3 max=0 type=3 flags=2 name=SAFE_VOL_STATE
        CTRL id=22 cur=1 min=0 max=0 type=1 flags=3 name=Door_Open_Duck
        CTRL id=23 cur=6 min=7 max=0 type=3 flags=3 name=Preset_FadeBalance
        CTRL id=24 cur=0 min=0 max=0 type=1 flags=2 name=AUDIO_CAMPING_MODE_SWITCH
    """.trimIndent()
    private val snapshot = SystemSounds.parseList(out)!!
    private val rows = SystemSounds.rows(snapshot)
    private fun row(key: String) = rows.first { it.key == key }

    @Test
    fun everythingIsParsed() {
        assertEquals((0..8).toList(), snapshot.groups.map { it.id })
        assertEquals((0..24).toList(), snapshot.controls.map { it.id })
        assertTrue(snapshot.errors.isEmpty())
    }

    @Test
    fun cardRows() {
        assertEquals(
            listOf("notify", "system", "ring", "chime", "touch", "lock", "unlock", "vehicle", "safety"),
            rows.map { it.key }
        )
        assertEquals(
            listOf("60%", "3 из 3", "25%", "Низко", "Выкл", "Вкл", "Выкл"),
            rows.filter { it.available }.map { SystemSounds.label(it) }
        )
    }

    @Test
    fun alarmSharesNotificationsKnob() {
        assertTrue(rows.none { it.key == "alarm" })
        assertEquals("Вместе с: будильник", row("notify").note)
        assertEquals(0..100, row("notify").let { it.min..it.max })
    }

    @Test
    fun ringIsSeparate() {
        val r = row("ring")
        assertEquals(30, SystemSounds.next(r, +1))
        assertEquals(20, SystemSounds.next(r, -1))
        assertFalse(r.note!!.contains("уведомления"))
        assertEquals("Меняет и другие звуки прошивки, назначение неизвестно: 1", r.note)
    }

    @Test
    fun systemIsOneToThree() {
        val r = row("system")
        assertEquals(1..3, r.min..r.max)
        assertEquals(1, SystemSounds.step(r))
        assertNull(SystemSounds.next(r, +1))
        assertEquals(2, SystemSounds.next(r, -1))
        assertEquals(1, SystemSounds.next(r.copy(value = 2), -1))
        assertNull("тише единицы машина не умеет", SystemSounds.next(r.copy(value = 1), -1))
        assertEquals("1 из 3", SystemSounds.label(r.copy(value = 1)))
        assertEquals("Меняет и другие звуки прошивки, назначение неизвестно: 9", r.note)
        for (v in 1..3) assertTrue(SystemSounds.accepts(r, v))
        for (v in listOf(-1, 0, 4, 60, 100)) assertFalse("$v", SystemSounds.accepts(r, v))
    }

    @Test
    fun systemWriteReplies() {
        assertTrue(SystemSounds.written("AUDIO_OK system=2 min=1 max=3 group=6", "system", 2).ok)
        val w = SystemSounds.written(
            "APPLY_FAIL evo-audio AUDIO_FAIL java.lang.IllegalArgumentException: value 50 out of 1..3", "system", 50
        )
        assertNull(w.value)
        assertEquals("значение вне диапазона", w.error)
    }

    @Test
    fun vehicleAndSafetyHaveNoGroup() {
        for (key in listOf("vehicle", "safety")) {
            val r = row(key)
            assertFalse(r.available)
            assertEquals("в прошивке нет отдельной группы", r.reason)
            assertNull(SystemSounds.next(r, +1))
            assertFalse(SystemSounds.accepts(r, 0))
        }
        assertEquals(
            "в прошивке нет отдельной группы",
            SystemSounds.written("APPLY_FAIL evo-audio AUDIO_FAIL java.lang.IllegalStateException: no group for usage 1002", "vehicle", 50).error
        )
    }

    @Test
    fun chimeAndSwitches() {
        val c = row("chime")
        assertEquals(Kind.STEPS, c.kind)
        assertEquals(0..2, c.min..c.max)
        assertNull(SystemSounds.next(c, -1))
        assertEquals(1, SystemSounds.next(c, +1))
        // Для выключателей машина сообщает пределы 0…0: берём 0/1 по типу.
        for (key in listOf("touch", "lock", "unlock")) {
            assertTrue(SystemSounds.accepts(row(key), 1))
            assertFalse(SystemSounds.accepts(row(key), 2))
        }
    }

    @Test
    fun musicGroupIsNotOffered() {
        val media = snapshot.groups.first { 1 in it.usages }
        assertEquals(0, media.id)
        assertTrue(listOf(4, 5, 6, 13, 1001, 1002).none { it in media.usages })
    }
}
