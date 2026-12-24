package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ловля оборотов и карточка RPM: чистая логика (docs/ENGINE-SIGNALS.md, «Ловля оборотов»). */
class RpmCaptureTest {

    // ── Карточка RPM: «нет данных» ≠ «выкл» ────────────────────────────────────────────

    @Test
    fun noDataIsNotOff() {
        assertEquals(EngineRpmCard.State.NO_DATA, EngineRpmCard.state(null, true))
        assertEquals(EngineRpmCard.State.NO_DATA, EngineRpmCard.state(Double.NaN, false))
        assertEquals("—", EngineRpmCard.text(null, null))
        assertEquals("—", EngineRpmCard.text(null, false))
        // 16-битный счётчик и отрицательное — не обороты.
        assertEquals("—", EngineRpmCard.text(65535.0, true))
        assertEquals("—", EngineRpmCard.text(-1.0, true))
    }

    @Test
    fun zeroIsOffOnlyWhenProven() {
        // Старый формат vehicle.json без признака — как раньше: «выкл».
        assertEquals("выкл", EngineRpmCard.text(0.0, null))
        assertEquals("выкл", EngineRpmCard.text(0.0, true))
        assertEquals("выкл", EngineRpmCard.text(VehicleGateway.ENGINE_ON_RPM_HV, true))
        // ID ни разу не показал работу ДВС: «0?», а не «выкл».
        assertEquals(EngineRpmCard.State.UNPROVEN, EngineRpmCard.state(0.0, false))
        assertEquals("0?", EngineRpmCard.text(0.0, false))
        assertEquals("120?", EngineRpmCard.text(120.0, false))
    }

    @Test
    fun runningShowsNumberRegardlessOfProof() {
        assertEquals(EngineRpmCard.State.ON, EngineRpmCard.state(850.0, false))
        assertEquals("850", EngineRpmCard.text(850.0, false))
        assertEquals("1234", EngineRpmCard.text(1234.4, true))
        assertEquals("301", EngineRpmCard.text(VehicleGateway.ENGINE_ON_RPM_HV + 1, null))
    }

    // ── ID ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun normalizeId() {
        assertEquals("0x2140016c", RpmCapture.normalizeId("0x2140016C"))
        assertEquals("0x2140016c", RpmCapture.normalizeId(" 2140016c "))
        assertEquals("0x2140016c", RpmCapture.normalizeId("0X2140016c"))
        // Формат EvoCar hex(): без ведущих нулей.
        assertEquals("0x16c", RpmCapture.normalizeId("0x0000016c"))
        assertNull(RpmCapture.normalizeId(""))
        assertNull(RpmCapture.normalizeId("0x"))
        assertNull(RpmCapture.normalizeId("0x0"))
        assertNull(RpmCapture.normalizeId("hello"))
        assertNull(RpmCapture.normalizeId("0x1234567890"))
        assertNull(RpmCapture.normalizeId(null))
    }

    @Test
    fun parseIdListDedupAndLimit() {
        val ids = RpmCapture.parseIdList("0x2140016c, 2140016C;0x21400170\nbad 0x21400171")
        assertEquals(listOf("0x2140016c", "0x21400170", "0x21400171"), ids)
        val many = (1..40).joinToString(" ") { "0x214001%02x".format(it) }
        assertEquals(RpmCapture.MAX_PROBE_IDS, RpmCapture.parseIdList(many).size)
        assertTrue(RpmCapture.parseIdList(null).isEmpty())
    }

    @Test
    fun watchListIncludesProbeIdsOnce() {
        val base = VehicleGateway.watchIds(emptyList())
        assertTrue(VehicleGateway.ENGINE_RPM_ID in base)
        val withProbe = VehicleGateway.watchIds(listOf("0x21400170", VehicleGateway.ENGINE_RPM_ID))
        assertEquals(base.size + 1, withProbe.size)
        assertTrue("0x21400170" in withProbe)
    }

    // ── Формат и трекер ────────────────────────────────────────────────────────────────

    @Test
    fun fmtIsLocaleIndependent() {
        assertEquals("850", RpmCapture.fmt(850.0))
        assertEquals("12.50", RpmCapture.fmt(12.5))
        assertEquals("-3", RpmCapture.fmt(-3.0))
        assertEquals("+1.5s", RpmCapture.rel(2_500, 1_000))
        assertEquals("+0.0s", RpmCapture.rel(0, 1_000))
    }

    @Test
    fun focusIdLoggedOnEveryChangeOthersThrottled() {
        val rpm = "0x2140016c"
        val other = "0x21600101"
        val t = RpmCapture.Tracker(0, setOf(rpm))
        val init = t.feed(0, mapOf(rpm to 0.0, other to 1.0))
        assertEquals(listOf("+0.0s INIT 0x2140016c=0"), init)
        // Фокусный — каждое изменение; прочий — не чаще 2 с от последней записи.
        val a = t.feed(200, mapOf(rpm to 10.0, other to 2.0))
        assertEquals(1, a.size)
        assertTrue(a[0], a[0].startsWith("+0.2s CHG 0x2140016c 0 -> 10 [0..10 n=1]"))
        val b = t.feed(400, mapOf(rpm to 10.0, other to 3.0))
        assertTrue(b.isEmpty())
        val c = t.feed(2_100, mapOf(rpm to 10.0, other to 4.0))
        assertEquals(listOf("+2.1s CHG 0x21600101 3 -> 4 [1..4 n=3]"), c)
        // Без изменений — пусто.
        assertTrue(t.feed(2_300, mapOf(rpm to 10.0, other to 4.0)).isEmpty())
        assertEquals(5, t.frames)
    }

    @Test
    fun startLikeJumpIsAlwaysLogged() {
        val id = "0x21400170"
        val t = RpmCapture.Tracker(0, emptySet())
        t.feed(0, mapOf(id to 0.0))
        // Не фокусный и в пределах 2 с — но 0 → 820 похоже на пуск: пишется как JUMP.
        val l = t.feed(300, mapOf(id to 820.0))
        assertEquals(1, l.size)
        assertTrue(l[0], l[0].contains("JUMP 0x21400170 0 -> 820"))
    }

    @Test
    fun contextLineEveryFiveSeconds() {
        val t = RpmCapture.Tracker(0, emptySet())
        assertTrue(t.feed(0, emptyMap(), "speed=0").any { it.endsWith("CTX speed=0") })
        assertFalse(t.feed(4_000, emptyMap(), "speed=1").any { it.contains("CTX") })
        assertTrue(t.feed(5_000, emptyMap(), "speed=2").any { it.endsWith("CTX speed=2") })
    }

    @Test
    fun markIsSingleLine() {
        val t = RpmCapture.Tracker(1_000, emptySet())
        assertEquals("+2.0s MARK ДВС завёлся x", t.mark(3_000, "ДВС завёлся\nx"))
    }

    @Test
    fun rankingPrefersRpmOverCounter() {
        val rpm = "0x21400170"
        val counter = "0x2140019c"
        val t = RpmCapture.Tracker(0, emptySet())
        val rpmSeq = listOf(0.0, 0.0, 900.0, 1100.0, 950.0, 1800.0, 800.0, 0.0)
        val ctrSeq = listOf(100.0, 200.0, 300.0, 400.0, 500.0, 600.0, 700.0, 65000.0)
        rpmSeq.indices.forEach { i -> t.feed(i * 300L, mapOf(rpm to rpmSeq[i], counter to ctrSeq[i])) }
        val s = t.summary()
        assertTrue(s.first(), s.first().startsWith("RANK ") && s.first().contains(rpm))
        assertTrue(RpmCapture.score(t.stats[rpm]!!) > 0)
        assertTrue(RpmCapture.score(t.stats[counter]!!) < 0)
        assertEquals(1, t.stats[rpm]!!.startLike)
    }

    // ── EvoCar dump и сравнение снимков ────────────────────────────────────────────────

    private val dumpOff = """
        EVOCAR_DUMP id=0x2140016c type=class java.lang.Integer access=1 change=1 min=0 max=0 areas=[0]
        EVOCAR_VALUE id=0x2140016c area=0 value=0
        EVOCAR_VALUE id=0x21400170 area=0 value=0
        EVOCAR_VALUE id=0x21400180 area=0 value=[1, 2, 3]
        EVOCAR_VALUE id=0x21400181 area=0 value=null
        EVOCAR_VALUE_ERROR id=0x21400182 area=0 SecurityException
        EVOCAR_VALUE id=0x21400183 area=0 value=false
        EVOCAR_VALUE id=0x21400184 area=4 value=21.5
        EVOCAR_VALUE id=0x21400185 area=0 value=40000
        EVOCAR_DUMP_END
    """.trimIndent()

    private val dumpOn = """
        EVOCAR_VALUE id=0x2140016c area=0 value=0
        EVOCAR_VALUE id=0x21400170 area=0 value=850
        EVOCAR_VALUE id=0x21400183 area=0 value=true
        EVOCAR_VALUE id=0x21400184 area=4 value=21.5
        EVOCAR_VALUE id=0x21400185 area=0 value=40100
    """.trimIndent()

    @Test
    fun parseDumpScalarsOnly() {
        val m = RpmCapture.parseDump(dumpOff)
        assertEquals(0.0, m["0x2140016c"]!!, 0.0)
        assertEquals(0.0, m["0x21400183"]!!, 0.0)
        assertEquals(21.5, m["0x21400184@4"]!!, 1e-9)
        assertFalse("массив пропущен", "0x21400180" in m)
        assertFalse("null пропущен", "0x21400181" in m)
        assertFalse("ошибка пропущена", "0x21400182" in m)
        assertEquals(5, m.size)
    }

    /** M10: обрезанный dump не снимок — иначе «пропавшие» ID попали бы в DIFF. */
    @Test
    fun truncatedDumpIsRejected() {
        val cut = dumpOff.lines().filterNot { it.trim() == RpmCapture.DUMP_END }.joinToString("\n")
        assertTrue("данные в обрезке есть", RpmCapture.parseDump(cut).isNotEmpty())
        assertNull(RpmCapture.parseCompleteDump(cut))
        assertNull(RpmCapture.parseCompleteDump("$cut\nEVOCAR_FAIL DeadObjectException"))
        assertNull(RpmCapture.parseCompleteDump("$cut\nEVOCAR_DUMP_EN"))
        assertEquals(RpmCapture.parseDump(cut), RpmCapture.parseCompleteDump("$cut\r\nEVOCAR_DUMP_END\r\n"))
    }

    private fun proof(vararg rpm: Double, stepMs: Long = 200L): Boolean {
        val p = EngineRpmProof()
        var t = 100_000L
        return rpm.any { v -> t += stepMs; p.feed(v, t) }
    }

    private val zeros = DoubleArray(5)
    private val idle = doubleArrayOf(900.0, 1240.0, 1180.0, 1210.0, 1150.0, 1190.0, 1130.0, 1170.0)

    /** M9: 16-битный счётчик проходит 300…12000, но признаком работы ДВС не становится. */
    @Test
    fun counterNeverBecomesProven() {
        val counter = DoubleArray(400) { (it * 170 % 65536).toDouble() }
        assertFalse(proof(*counter, *counter))
        // Счётчик обнулился, не дойдя до 12000: роста с колебаниями не было.
        assertFalse(proof(*zeros, *DoubleArray(50) { it * 100.0 }, *zeros))
        assertFalse("старое правило: просто кадры выше порога", proof(*idle, *idle))
    }

    @Test
    fun engineCycleIsProof() {
        assertTrue(proof(*zeros, *idle, *zeros))
        assertFalse("ДВС ещё работает", proof(*zeros, *idle, *idle))
        assertFalse("разрыв потока — цикл не засчитан", proof(*zeros, *idle, *zeros, stepMs = 10_000L))
    }

    /** Кадры с машины 22.12.2026 19:53 (55 с работы ДВС на 84–89 км/ч), `0x2140016c`, 1 Гц. */
    @Test
    fun realTripCycleIsProof() {
        val run = doubleArrayOf(
            1299.0, 1303.0, 1452.0, 1497.0, 1504.0, 1501.0, 1497.0, 1507.0, 1498.0, 1501.0, 1504.0, 1500.0,
            1491.0, 1493.0, 1499.0, 1508.0, 1492.0, 1500.0, 1496.0, 1497.0, 1494.0, 1500.0, 1260.0
        )
        assertTrue(proof(*zeros, *run, *zeros, stepMs = 1_000L))
        assertEquals("1508", EngineRpmCard.text(1508.0, false))
    }

    /** L1: итог из UI, пока поток чтения добавляет новые ID. */
    @Test
    fun stopDuringFeedIsSafe() {
        val t = RpmCapture.Tracker(0L, emptySet())
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val feeder = kotlin.concurrent.thread {
            runCatching {
                for (i in 0 until 4_000) t.feed(i.toLong(), mapOf("0x$i" to 1.0, "0x${i / 2}" to i.toDouble()))
            }.onFailure(errors::add)
        }
        while (feeder.isAlive) runCatching { t.summary() }.onFailure(errors::add)
        feeder.join()
        assertTrue("$errors", errors.isEmpty())
        assertEquals(4_000, t.frames)
    }

    @Test
    fun diffPutsRpmLikeFirst() {
        val d = RpmCapture.diffDumps(RpmCapture.parseDump(dumpOff), RpmCapture.parseDump(dumpOn))
        assertEquals("0x21400170", d.first().id)
        assertEquals("DIFF 5 0x21400170 0 -> 850", RpmCapture.formatDiff(d.first()))
        // Не изменившиеся (0x2140016c, 0x21400184@4) в сравнение не попадают.
        assertFalse(d.any { it.id == "0x2140016c" || it.id == "0x21400184@4" })
        assertTrue(d.any { it.id == "0x21400183" && it.after == 1.0 })
        assertTrue(d.any { it.id == "0x21400185" })
    }
}
