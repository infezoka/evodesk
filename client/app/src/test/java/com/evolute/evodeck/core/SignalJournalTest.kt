package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalJournalTest {

    @Test
    fun missingSignalsAreReportedOnceAfterWarmUp() {
        val p = SignalPresence(frames = 3)
        val want = listOf("0x1", "0x2", "0x3")
        assertNull(p.feed(want, mapOf("0x1" to 1.0)))
        assertNull(p.feed(want, mapOf("0x1" to 1.0, "0x2" to 0.0))) // пришёл позже — не «нет»
        assertEquals("сигналы: нет 1 из 3 — 0x3", p.feed(want, mapOf("0x1" to 1.0)))
        assertNull(p.feed(want, emptyMap()))
        val all = SignalPresence(frames = 1)
        assertEquals("сигналы: приходят все 1", all.feed(listOf("0x1"), mapOf("0x1" to 0.0)))
    }

    /** Машина тестера 23.12.2026: кадр со всем, кроме того, чего нет в CarService. */
    @Test
    fun testerCarReportNamesFuelAndSetpoint() {
        val absent = setOf("0x2140019c", "0x21600142", "0x214028c3", "0x216004b0", "0x216004b5")
        val want = VehicleGateway.watchIds(emptyList())
        assertTrue(VehicleGateway.ENGINE_RPM_ID in want && want.containsAll(absent))
        val line = "EVOCAR_T t=1798027392367 " + want.joinToString(" ") { "$it=" + if (it in absent) "ERR" else "2" }
        val s = VehicleGateway.parseLine(line)
        assertEquals(2.0, s.engineRpm!!, 0.0)
        assertNull(s.fuel)
        assertEquals("2?", EngineRpmCard.text(s.engineRpm, proven = false))
        val report = SignalPresence(frames = 1).feed(want, s.raw)!!
        assertEquals(absent, Regex("0x[0-9a-f]+").findAll(report).map { it.value }.toSet())
    }

    @Test
    fun engineStartsAndStopsAreLoggedWithPeak() {
        val log = EngineRpmLog()
        val out = ArrayList<String>()
        fun feed(vararg v: Double?) = v.forEach { log.feed(it, proven = false)?.let(out::add) }
        feed(null, 2.0, 2.0, 2.0)
        feed(1200.0, 2.0)                      // одиночный всплеск — не пуск
        feed(900.0, 1300.0, 1250.0, 1240.0)
        feed(null, 100.0, 2.0, 2.0, 2.0)
        assertEquals(3, out.size)
        assertEquals("обороты ДВС: первое значение 2, цикл пуска ещё не пройден", out[0])
        assertEquals("ДВС заработал: 1250 об/мин", out[1])
        assertEquals("ДВС остановился: 2, максимум 1300 об/мин", out[2])
    }

    @Test
    fun counterIsNotAnEngineAndLogIsBounded() {
        val log = EngineRpmLog()
        log.feed(0.0, false)
        repeat(10) { assertNull(log.feed(60_000.0 + it, false)) }
        val short = EngineRpmLog(left = 2)
        val lines = (0 until 60).mapNotNull { short.feed(if (it / 5 % 2 == 0) 0.0 else 1000.0, false) }
        assertEquals(2, lines.size)
    }
}
