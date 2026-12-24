package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScenarioTimingTest {

    private class MemPrefs {
        var value: String? = null
        fun once() = BootOnce({ value }, { value = it })
    }

    @Test
    fun bootReadyOncePerBootAcrossStarts() {
        val prefs = MemPrefs()
        val boot = BootMark(count = 12, wallMs = 1_000_000L)
        // Два старта рантайма (два открытия Home, даже новый процесс) — одно событие.
        assertTrue(prefs.once().shouldFire(boot))
        assertFalse(prefs.once().shouldFire(boot))
        assertFalse(prefs.once().shouldFire(boot.copy(wallMs = 1_000_020L)))
        // Новая загрузка — снова.
        assertTrue(prefs.once().shouldFire(BootMark(count = 13, wallMs = 5_000_000L)))
        assertFalse(prefs.once().shouldFire(BootMark(count = 13, wallMs = 5_000_000L)))
    }

    @Test
    fun bootWithoutCountUsesWallTolerance() {
        val prev = BootMark(null, 1_000_000L)
        assertFalse(ScenarioTiming.isNewBoot(prev, BootMark(null, 1_000_000L + 500)))
        assertTrue(ScenarioTiming.isNewBoot(prev, BootMark(null, 1_000_000L + 10 * 60_000)))
        assertTrue(ScenarioTiming.isNewBoot(null, prev))
    }

    @Test
    fun bootMarkCodec() {
        assertEquals(BootMark(7, 42L), BootMark.decode(BootMark(7, 42L).encode()))
        assertEquals(BootMark(null, 42L), BootMark.decode(BootMark(null, 42L).encode()))
        assertEquals(null, BootMark.decode("мусор"))
        assertEquals(null, BootMark.decode(null))
    }

    @Test
    fun timeNotRepeatedOnRestartWithinMinute() {
        val g = MinuteGate()
        assertTrue(g.next("07:30"))
        assertFalse(g.next("07:30")) // перезапуск рантайма в ту же минуту
        assertTrue(g.next("07:31"))
    }

    @Test
    fun staleOrSleepingGivesEmptyValues() {
        val v = mapOf("speed" to 50.0)
        assertEquals(v, ScenarioTiming.tickValues(true, 10_000L, 11_000L) { v })
        // Снимок старше 3 с — замороженные данные.
        assertEquals(emptyMap<String, Double>(), ScenarioTiming.tickValues(true, 10_000L, 13_001L) { v })
        // Нет потока вообще.
        assertEquals(emptyMap<String, Double>(), ScenarioTiming.tickValues(true, null, 13_001L) { v })
        // Сон.
        assertEquals(emptyMap<String, Double>(), ScenarioTiming.tickValues(false, 10_000L, 10_500L) { v })
    }

    @Test
    fun staleValuesDoNotFireThreshold() {
        val r = Rule(
            "hot", "hot", true,
            listOf(Trigger.Threshold("speed", CmpOp.GT, 30.0)),
            emptyList(), listOf(Action.Notify("x")), 0L, 0
        )
        val e = ScenarioEngine(ActionSink.DRY_RUN)
        e.setRules(listOf(r))
        val now = 100_000L
        e.tick(now, ScenarioTiming.tickValues(true, now, now) { mapOf("speed" to 10.0) })
        // Последний сигнал 60 с назад — «замороженные» 80 км/ч не должны сработать.
        val done = e.tick(now + 60_000, ScenarioTiming.tickValues(true, now, now + 60_000) { mapOf("speed" to 80.0) })
        assertTrue(done.isEmpty())
    }

    @Test
    fun wakeEdgeGivesAccOnOnlyOnTransition() {
        val w = WakeEdge()
        w.onAwake(true) // первое значение — не переход
        assertFalse(w.take())
        w.onAwake(false)
        w.onAwake(true)
        assertTrue(w.take())
        assertFalse(w.take())
        w.onAwake(false)
        w.onAwake(true)
        w.onAwake(false) // снова уснули до тика — события нет
        assertFalse(w.take())
    }
}
