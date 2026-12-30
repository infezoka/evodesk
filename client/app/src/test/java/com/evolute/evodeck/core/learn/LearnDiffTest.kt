package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.ReferenceNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Сравнение снимков: сигнал действия находится, шум отсеивается с причиной. */
class LearnDiffTest {

    private val fog = LearnCatalog.byId("light.rear_fog")!!
    private val status = "0x21400451"
    private val request = "0x214002ed"
    private val names = Names260717.TABLE + mapOf(
        "0x21409001" to "IVI_VIN_PART", "0x21409002" to "IVI_CLOCK_MINUTE", "0x21409003" to "TBOX_ROLLINGCOUNTER",
        "0x21409004" to "IVI_DRIVINGUPDATE", "0x21609005" to "AC_EVAPVALUE", "0x21409006" to "EMS_SOMETHING"
    )
    private val calm = mapOf(
        status to 0.0, request to 2.0, "0x21409001" to 7.0, "0x21409002" to 10.0, "0x21409003" to 3.0,
        "0x21409004" to 0.0, "0x21609005" to 5.5, "0x21409006" to 1.0, "0x21400177" to 0.0
    )

    private fun snap(at: Long, vararg v: Pair<String, Double>) = LearnSnapshot(at, calm + v, mapOf(status to 1, request to 2))
    private val idle = listOf(snap(1_000), snap(5_000))

    @Test
    fun rearFogIsFoundUnderMovedNumbers() {
        val r = LearnDiff.compare(fog, idle, listOf(snap(60_000, status to 1.0, request to 1.0)), snap(90_000), names)
        assertEquals(status, r.expectedKey)
        val c = r.candidates.first()
        assertEquals(status, c.key)
        assertEquals("BCM_REARFOGLAMPSTATUS", c.name)
        assertEquals("INT32", c.type)
        assertEquals(1, c.access)
        assertEquals("$status: 0 → 1 → 0", c.line)
        assertEquals(Evidence.TOGGLED, c.evidence)
        assertTrue(c.expected)
        assertEquals(listOf(status, request), r.candidates.map { it.key })
        assertEquals(setOf(status, request), r.changed)
        assertEquals("Ожидаемый сигнал $status изменился", r.expectedNote)
    }

    @Test
    fun noiseIsHiddenWithReason() {
        val on = snap(60_000, status to 1.0, "0x21409001" to 8.0, "0x21409002" to 11.0, "0x21409003" to 9.0,
            "0x21409004" to 1.0, "0x21609005" to 6.5, "0x21409006" to 2.0)
        val r = LearnDiff.compare(fog, idle, listOf(on), snap(90_000), names)
        assertEquals(listOf(status, "0x21409004"), r.candidates.map { it.key })
        assertEquals(
            mapOf("0x21409001" to NoiseReason.NAME, "0x21409002" to NoiseReason.NAME, "0x21409003" to NoiseReason.NAME,
                "0x21609005" to NoiseReason.ANALOG, "0x21409006" to NoiseReason.NAME),
            r.noise.associate { it.key to it.reason }
        )
    }

    @Test
    fun jitterCountersAndHolesAreNotCandidates() {
        val before = listOf(snap(1_000, "0x21409010" to 1.0, "0x21409011" to 4.0, "0x21409012" to 1.0, "0x21409014" to 0.0), snap(5_000, "0x21409010" to 2.0, "0x21409011" to 4.0, "0x21409012" to 1.0, "0x21409014" to 0.0))
        val on = snap(60_000, "0x21409010" to 5.0, "0x21409011" to 6.0, "0x21409012" to 1_700_000_000.0, "0x21409013" to 1.0, "0x21409014" to 1.0)
        val off = snap(90_000, "0x21409010" to 7.0, "0x21409011" to 9.0, "0x21409012" to 1.0, "0x21409013" to 0.0)
        val r = LearnDiff.compare(fog, before, listOf(on), off, emptyMap())
        assertEquals(
            mapOf("0x21409010" to NoiseReason.JITTER, "0x21409011" to NoiseReason.COUNTER, "0x21409012" to NoiseReason.COUNTER,
                "0x21409013" to NoiseReason.GONE, "0x21409014" to NoiseReason.GONE),
            r.noise.associate { it.key to it.reason }
        )
        assertTrue(r.candidates.isEmpty())
        assertNull("таблицы нет — ждать нечего", r.expectedKey)
        assertNull(r.expectedNote)
    }

    @Test
    fun missingOrPartialReturnIsWeakerEvidence() {
        val on = snap(60_000, status to 1.0)
        assertEquals(Evidence.CHANGED, LearnDiff.compare(fog, idle, listOf(on), null, names).candidates.single().evidence)
        assertEquals(Evidence.NOT_RETURNED, LearnDiff.compare(fog, idle, listOf(on), on, names).candidates.single().evidence)
        val silent = LearnDiff.compare(fog, idle, listOf(snap(60_000)), snap(90_000), names)
        assertTrue(silent.expectedNote!!, silent.expectedNote!!.contains("не изменился"))
    }

    /** Старый номер команды у тестера — уже другой сигнал: подсказкой он не становится. */
    @Test
    fun oldNumberIsNeverExpectedWithoutName() {
        val old = fog.readId!!
        val on = LearnSnapshot(60_000, calm + (old to 1.0))
        val base = listOf(1_000L, 5_000L).map { LearnSnapshot(it, calm + (old to 0.0)) }
        val r = LearnDiff.compare(fog, base, listOf(on), null, names - status)
        assertNull(r.expectedKey)
        assertFalse(r.candidates.single().expected)
    }

    @Test
    fun otherActionIsNamedAndRankedLower() {
        val heat = LearnCatalog.byId("glass.rear_heat")!!
        val key = LearnNames.resolve(heat.readId!!, names)!!
        val other = idle.map { LearnSnapshot(it.atMs, it.values + (key to 0.0)) }
        val r = LearnDiff.compare(fog, other, listOf(snap(60_000, key to 1.0, "0x21409004" to 1.0)), snap(90_000, key to 0.0), names)
        assertEquals(listOf("0x21409004", key), r.candidates.map { it.key })
        assertEquals(heat.title, r.candidates.last().otherAction)
    }

    @Test
    fun liveStreamGivesExactTimeAndRevealsFlicker() {
        val live = LiveTracker()
        live.feed(4_000, mapOf(status to 0.0, "0x21409004" to 0.0))
        live.feed(31_234, mapOf(status to 1.0))
        repeat(LiveTracker.MAX + 3) { live.feed(32_000L + it, mapOf("0x21409004" to (it % 2 + 1).toDouble())) }
        val on = snap(60_000, status to 1.0, "0x21409004" to 1.0)
        val r = LearnDiff.compare(fog, idle, listOf(on), snap(90_000), names, live.snapshot())
        val c = r.candidates.single()
        assertEquals(31_234L, c.changedAtMs)
        assertTrue(c.exactTime)
        assertEquals(NoiseReason.JITTER, r.noise.single().reason)
        val plain = LearnDiff.compare(fog, idle, listOf(on), snap(90_000), names).candidates.first()
        assertEquals(60_000L, plain.changedAtMs)
        assertFalse(plain.exactTime)
    }

    @Test
    fun setpointIsFloatAndFanSpeedIsNotNoise() {
        val temp = LearnCatalog.byId("climate.temp")!!
        val key = LearnNames.resolve(temp.readId!!, names)!!
        val base = listOf(1_000L, 5_000L).map { LearnSnapshot(it, mapOf(key to 22.0)) }
        val r = LearnDiff.compare(temp, base, listOf(LearnSnapshot(9_000, mapOf(key to 24.5))), LearnSnapshot(12_000, mapOf(key to 22.0)), names)
        assertEquals("$key: 22 → 24.50 → 22", r.candidates.single().line)
        assertEquals("FLOAT", r.candidates.single().type)
        assertFalse(LearnNoise.byName("AC_BLOWERSPEEDLEVEL"))
    }

    /** Режим езды: менялся не ожидаемый, а похожий сигнал; группа VCU не считается шумом, у каждого положения своё значение. */
    @Test
    fun modesAreToldApartByValue() {
        val drive = LearnCatalog.byId("drive.mode")!!
        assertTrue(drive.multi)
        val mode = "0x21409030"
        val any = "0x21409031"
        val named = names + (mode to "VCU_DRIVEMODE_STS") + (any to "VCU_BUSY")
        fun s(at: Long, m: Double, x: Double) = LearnSnapshot(at, mapOf(mode to m, any to x))
        val r = LearnDiff.compare(drive, listOf(s(1, 1.0, 0.0), s(2, 1.0, 0.0)), listOf(s(3, 1.0, 0.0), s(4, 2.0, 1.0), s(5, 3.0, 1.0)), s(6, 1.0, 0.0), named)
        assertEquals("ожидаемый — по имени, а не по похожести", "0x21400163", r.expectedKey)
        assertTrue(r.expectedNote!!, r.expectedNote!!.contains("не изменился"))
        assertEquals(listOf(mode, any), r.candidates.map { it.key })
        val c = r.candidates.first()
        assertEquals("$mode: 1 → 1 → 2 → 3 → 1", c.line)
        assertTrue(c.hinted && c.distinct && !c.expected)
        assertFalse(r.candidates.last().distinct)
        assertEquals("первое изменение — на втором положении", 4L, c.changedAtMs)
        assertEquals(NoiseReason.NAME, LearnDiff.compare(fog, listOf(s(1, 1.0, 0.0), s(2, 1.0, 0.0)), listOf(s(4, 2.0, 0.0)), null, named).noise.single().reason)
    }

    /** Сигналы действий под фильтр по имени не попадают, номера — с известными именами. */
    @Test
    fun catalogIsConsistent() {
        fun <T> unique(l: List<T>) = assertEquals(l.groupingBy { it }.eachCount().filterValues { it > 1 }.keys, emptySet<T>())
        unique(LearnCatalog.ALL.map { it.id })
        unique(LearnCatalog.ALL.map { it.title })
        unique(LearnCatalog.ALL.mapNotNull { it.readId })
        for (a in LearnCatalog.ALL) {
            assertTrue(a.id, a.positions.isNotEmpty() && a.positions.toSet().size == a.positions.size)
            assertTrue("${a.id}: искать не по чему", a.readId != null || a.newName != null || a.noSignal != null)
            assertFalse("${a.id}: либо сигнал, либо причина", a.readId != null && (a.newName != null || a.noSignal != null))
            Regex(a.hint)
            if (a.writeId != null) assertNotNull(a.id, a.writeName)
            val read = a.readId ?: continue
            assertNotNull(a.id, a.readName)
            assertFalse("${a.id} ${a.readName}", LearnNoise.byName(a.readName) && !a.hinted(a.readName))
            assertEquals(a.id, (Names260717.IDS + Names260717.READ_ONLY)[a.readName], LearnNames.resolve(read, Names260717.TABLE))
            assertEquals(a.id, read, LearnNames.resolve(read, ReferenceNames.NAMES))
        }
    }

    @Test
    fun hintsCatchUsualNamesOnly() {
        fun hit(id: String, name: String) = LearnCatalog.byId(id)!!.hinted(name)
        mapOf("drive.mode" to "IVI_DRIVEMODE", "drive.regen" to "VCU_REGENLEVEL", "ambient.color" to "IVI_ALCTHEMEMODESET",
            "ambient.color" to "IVI_COLORSETR", "body.charge_port" to "BCM_CHARGELIDSTATUS", "body.charge_port" to "OBC_CHRGPORTSTS",
            "glass.mirror_fold" to "IVI_MIRRORFOLDSET").forEach { (a, n) -> assertTrue("$a $n", hit(a, n)) }
        assertFalse(hit("body.charge_port", "BCM_FUELCAPSTATUS"))
        assertFalse(hit("drive.mode", "AC_AUTOMODE"))
        assertFalse(LearnCatalog.byId("light.rear_fog")!!.hinted("BCM_X"))
    }

    @Test
    fun customActionIsStableByTitle() {
        val a = LearnCatalog.custom("  Массаж   сиденья ")!!
        assertEquals("Массаж сиденья", a.title)
        assertEquals(a.id, LearnCatalog.custom("массаж сиденья")!!.id)
        assertTrue(a.id.startsWith(LearnCatalog.CUSTOM) && a.multi)
        assertNull(LearnCatalog.custom("  "))
    }

    @Test
    fun wholeWordsOnly() {
        listOf("X_VIN", "IVI_VIN_CODE", "TBOX_DATE", "IVI_CHARGESTARTTIMEVALID", "ESP_SUMOFEDGEFRWSS", "VCU_GEAR").forEach { assertTrue(it, LearnNoise.byName(it)) }
        listOf("IVI_DRIVINGMODE", "IVI_UPDATESTS", "IVI_SECOND_ROW_LAMP", "IVI_DAYLIGHTLAMP").forEach { assertFalse(it, LearnNoise.byName(it)) }
        assertFalse(LearnNoise.byName(null))
        assertFalse("хоть один синоним по делу", LearnNoise.byName("VCU_X|BCM_X"))
    }

    @Test
    fun snapshotKeepsZonesAndRejectsTruncatedDump() {
        val body = buildString {
            for (i in 0 until 100) append("EVOCAR_DUMP id=0x2140%04x type=class java.lang.Integer access=1 change=1\nEVOCAR_VALUE id=0x2140%04x area=0 value=$i\n".format(i, i))
            append("EVOCAR_DUMP id=0x25400500 type=class java.lang.Integer access=3 change=1 areas=[1, 4]\n")
            append("EVOCAR_VALUE id=0x25400500 area=1 value=2\nEVOCAR_VALUE id=0x25400500 area=4 value=3\n")
        }
        val s = LearnSnapshot.parse(body + "EVOCAR_DUMP_END\n", 5L)
        assertEquals(2.0, s.values["0x25400500@1"]!!, 0.0)
        assertEquals(3.0, s.values["0x25400500@4"]!!, 0.0)
        assertEquals(3, s.access["0x25400500"])
        assertTrue(runCatching { LearnSnapshot.parse(body, 5L) }.isFailure)
    }

    /** Значения закрытых групп (связь, ключи) в пакет логов не идут. */
    @Test
    fun sessionReportHidesPrivateValues() {
        val on = snap(60_000, status to 1.0, "0x21409020" to 77.0)
        val base = idle.map { LearnSnapshot(it.atMs, it.values + ("0x21409020" to 42.0)) }
        val text = LearnDiff.compare(fog, base, listOf(on), null, names + ("0x21409020" to "TBOX_SOMETHING")).toText(fog, "abc")
        assertTrue(text, text.contains("CAND $status: 0 → 1 BCM_REARFOGLAMPSTATUS INT32 access=1 CHANGED EXPECTED"))
        assertTrue(text, text.contains("0x21409020: изменилось TBOX_SOMETHING"))
        assertFalse(text, text.contains("77") || text.contains("42"))
    }
}
