package com.evolute.evodeck.core.brakelight

import com.evolute.evodeck.core.GearMapper.Gear
import com.evolute.evodeck.core.brakelight.PedalCatch.Press
import com.evolute.evodeck.core.brakelight.PedalCatch.Stock
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PedalCatchTest {

    private val stock = "0x21400143"
    private val other = "0x214001a1"
    private val names = mapOf(
        stock to "VCU_BRAKEPEDALSTATE", other to "ESP_BRAKPEDAL_MODE_STATUS", "0x21400144" to "VCU_BRAKEPEDALSTATEVALID",
        "0x21400443" to "PEPS_PRESSBRAKEIND", "0x21402840" to "LAMP_BRAKE", "0x21600101" to "BMS_CURRENT"
    )

    /** Снимки трёх нажатий: у каждого сигнала семь значений — до, нажата, отпущена… */
    private fun run(vararg rows: Pair<String, List<Number?>>, delays: Map<String, Int> = emptyMap(), key: String? = stock): PedalCatch.Report {
        fun shot(i: Int) = rows.mapNotNull { (k, v) -> v[i]?.let { k to it.toDouble() } }.toMap()
        return PedalCatch.compare(listOf(shot(0), shot(0)), (0 until 3).map { Press(shot(1 + 2 * it), shot(2 + 2 * it)) }, names, key, delays)
    }

    private val sync = listOf(0, 1, 0, 1, 0, 1, 0)
    private val flat = List(7) { 0 }

    @Test
    fun workingStockIsConfirmedAndComesFirst() {
        val r = run(other to sync, stock to sync, "0x21400500" to flat, delays = mapOf(stock to 30, other to 0))
        assertEquals(Stock.OK, r.stock)
        assertFalse(r.stockBroken)
        assertEquals(listOf(stock, other), r.candidates.map { it.key })
        assertEquals("0→1→0→1→0→1→0", r.candidates[0].line)
        assertEquals(30, r.candidates[0].delayMs)
        assertTrue(r.candidates.all { it.binary && it.selectable })
    }

    @Test
    fun replacementIsOfferedWhenStockIsSilentConstantOrStrange() {
        assertEquals(Stock.MISSING, run(other to sync).stock)
        assertEquals(Stock.MISSING, run(other to sync, key = null).stock)
        assertEquals(Stock.CONSTANT, run(other to sync, stock to flat).stock)
        val r = run(other to sync, stock to listOf(0, 1, 1, 1, 1, 0, 0))
        assertEquals(Stock.STRANGE, r.stock)
        assertTrue(r.stockNote, r.stockNote.contains("0→0→1→1→1→1→0→0"))
        assertTrue("педаль нажимали, штатный не ответил", r.stockBroken)
        assertEquals(listOf(other), r.candidates.map { it.key })
        assertEquals("странный остаётся в отчёте", listOf(stock), r.partial.map { it.key })
    }

    @Test
    fun nothingFoundMeansNoCandidateAndNoVerdictByItself() {
        // Менялся один раз из трёх, пропал в одном снимке, менялся сам.
        val r = run(stock to flat, "0x21400500" to listOf(0, 1, 0, 0, 0, 0, 0), "0x21400501" to listOf(0, 1, 0, 1, null, 1, 0))
        assertTrue(r.candidates.isEmpty())
        assertFalse("может, педаль и не нажимали: сами штатный не отключаем", r.stockBroken)
        assertEquals(2, r.partial.size)
        val noisy = PedalCatch.compare(
            listOf(mapOf(other to 0.0), mapOf(other to 1.0)), List(3) { Press(mapOf(other to 1.0), mapOf(other to 0.0)) }, names, stock
        )
        assertTrue(noisy.candidates.isEmpty())
        assertEquals(1, noisy.jitter)
    }

    @Test
    fun doubtfulCandidatesAreExplainedAndUnfitAreNotSelectable() {
        val r = run(
            "0x21400443" to sync, "0x21402840" to sync, "0x21400999" to sync, "0x21400144" to sync, "0x21400500@4" to sync,
            other to listOf(1, 0, 1, 0, 1, 0, 1)
        )
        val by = r.candidates.associateBy { it.key }
        assertTrue(by.getValue("0x21400443").warn!!.contains("подсказка"))
        assertTrue(by.getValue("0x21402840").warn!!.contains("лампы"))
        assertTrue("без имени", by.getValue("0x21400999").warn!!.contains("неизвестно"))
        assertTrue(by.getValue(other).warn!!.contains("наоборот"))
        assertFalse("достоверность — не педаль", by.getValue("0x21400144").selectable)
        assertFalse("поток зону не читает", by.getValue("0x21400500@4").selectable)
        assertTrue(r.stockBroken)
        // Одних негодных мало, чтобы отключить штатный.
        assertFalse(run("0x21400144" to sync).stockBroken)
    }

    @Test
    fun analogValueThatNeverRepeatsIsNotAPedal() {
        assertTrue(run("0x21600101" to listOf(0, 5, 0, 6, 0, 7, 0)).candidates.isEmpty())
    }

    @Test
    fun shortlistComesFromTheFirstPress() {
        val many = (0 until 30).associate { "0x214010%02x".format(it) to 0.0 }
        val short = PedalCatch.shortlist(
            listOf(many + (stock to 0.0), many + (stock to 0.0)), Press(many.mapValues { 1.0 } + (stock to 1.0), many + (stock to 0.0)), names, stock
        )
        assertEquals(PedalCatch.POLL_MAX, short.size)
        assertEquals(stock, short.first().key)
    }

    @Test
    fun delayIsCountedFromTheFirstChangedSignal() {
        val t = PedalTiming(mapOf(stock to 1.0, other to 1.0, "0x1" to 1.0))
        t.begin()
        t.see(100, stock, 0.0); t.see(140, other, 1.0); t.see(200, stock, 1.0); t.see(260, stock, 1.0); t.step(60)
        t.begin()
        t.see(1000, other, 1.0); t.see(1040, stock, 1.0); t.see(1050, stock, null); t.step(80)
        assertEquals(mapOf(stock to 50, other to 0), t.delays())
        assertNull("не ответил — не измерено", t.delays()["0x1"])
        assertEquals(80L, t.stepMs())
        // Чтение отдельными запусками: шаг в секунды, задержки нет.
        val slow = PedalTiming(mapOf(stock to 1.0))
        slow.begin()
        slow.see(1, stock, 1.0); slow.step(4_000)
        assertNull(slow.stepMs())
        assertTrue(slow.delays().isEmpty())
    }

    @Test
    fun onlyInParkWithFreshData() {
        assertNull(PedalCatch.refusal(Gear.P, 0, 200))
        assertNull(PedalCatch.refusal(Gear.P, null, 200))
        assertNotNull(PedalCatch.refusal(Gear.D, 0, 200))
        assertNotNull(PedalCatch.refusal(null, 0, 200))
        assertNotNull(PedalCatch.refusal(Gear.P, 3, 200))
        assertNotNull(PedalCatch.refusal(Gear.P, 0, null))
        assertNotNull(PedalCatch.refusal(Gear.P, 0, PedalCatch.STALE_MS + 1))
    }

    @Test
    fun reportNamesSignalsAndHidesForeignValues() {
        val r = run(other to sync, stock to flat, "0x21400999" to listOf(0, 42, 0, 42, 0, 42, 0), delays = mapOf(other to 0))
        val text = PedalCatch.toText(r, "сейчас", 90)
        assertTrue(text, text.contains("CAND $other ESP_BRAKPEDAL_MODE_STATUS 0→1→0→1→0→1→0 delay=0"))
        assertTrue(text, text.contains("штатный $stock не меняется: всегда 0"))
        assertTrue(text, text.contains("шаг опроса 90 мс"))
        assertFalse("сигнал без имени — без значений", text.contains("42"))
        assertTrue(PedalCatch.toText(run(stock to flat), "сейчас", null).contains("подходящих сигналов нет"))
    }

    /** Ловля и экран машину только читают. */
    @Test
    fun catchNeverWritesToTheCar() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        for (p in listOf("core/brakelight/PedalCatchRuntime.kt", "core/brakelight/PedalCatch.kt", "core/brakelight/PedalSignal.kt", "ui/diagnostics/PedalBlock.kt")) {
            val t = File(root, "com/evolute/evodeck/$p").readText()
            for (bad in listOf("CarServeLink", "EvoCar ", "setenforce", "Settings.", "testPulse", ".shell(", "SelinuxWindow")) assertFalse("$p: $bad", t.contains(bad))
        }
    }
}
