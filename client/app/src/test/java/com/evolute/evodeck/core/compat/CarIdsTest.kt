package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.EngineRpmProof
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.trip.TripSample
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Чтение по именам: прошивка тестера `SW:2.29.C_260717_1452_00`, compat-names.txt из пакета 23.12.2026. */
class CarIdsTest {

    private val rpm = VehicleGateway.ENGINE_RPM_ID
    private val tester = CarIds.of(Names260717.TABLE)

    @After
    fun reset() = CarIds.resetForTest()

    @Test
    fun referenceFirmwareIsNotTouched() {
        val same = CarIds.of(ReferenceNames.ALL)
        assertTrue(same.same)
        val line = "EVOCAR_T t=1 $rpm=900 0x21400364=1"
        assertEquals(line, same.toReference(line))
        assertTrue("обрывок таблицы — не повод переводить", CarIds.of(mapOf("0x21400177" to "EMS_ENGSPEED")).same)
        assertTrue(CarIds.of(emptyMap()).same)
    }

    @Test
    fun knownSignalsMoveByName() {
        mapOf(
            rpm to "0x21400177", "0x21400149" to "0x21400151", "0x21400143" to "0x2140014b",
            "0x216004b5" to "0x216004c6", "0x216004b0" to "0x216004c1", "0x214004ba" to "0x214004cb",
            "0x214004b9" to "0x214004ca", "0x214028c2" to "0x214028c2"
        ).forEach { (ours, car) -> assertEquals(ReferenceNames.ALL[ours], car, tester.actual(ours)) }
        assertTrue(tester.gone.isEmpty())
        assertTrue("тип значения не меняется", tester.moved.all { it.key.take(6) == it.value.take(6) })
    }

    @Test
    fun streamAsksRealIdsAndAnswerComesBackAsOurs() {
        val asked = VehicleGateway.streamIds(tester, listOf("0x21400999"))
        assertTrue(asked.containsAll(listOf("0x21400177", "0x216004c6", "0x21400999")))
        val s = VehicleGateway.parseLine(tester.toReference("EVOCAR_T t=5 0x214028c2=0 0x21400177=1180 0x2140014b=1 0x216004c6=22.5 0x216004c1=ERR"))
        assertEquals(1180.0, s.raw.getValue(rpm), 0.0)
        assertEquals(true, s.brake)
        assertEquals(22.5, s.climate!!, 0.0)
        assertNull(s.batteryTemp)
        assertEquals(5L, s.ts)
    }

    /** Улица, PM2.5, AQS, компрессор: под новыми номерами, а старый номер улицы и флага — уже другой сигнал. */
    @Test
    fun airSignalsAreReadByName() {
        val line = "EVOCAR_T t=1 0x216004ac=4 0x214004ad=0 0x214004d0=6 0x214004d1=0 0x214004bb=1 0x214004b8=1 0x2140043a=4"
        val raw = VehicleGateway.parseLine(tester.toReference(line)).raw
        val s = com.evolute.evodeck.core.climate.ClimateSignals.fromRaw(raw, 1L)
        assertEquals(4.0, s.outsideTemp!!, 0.0)
        assertEquals(6, s.pm25In)
        assertEquals(1, s.airQuality)
        assertEquals(true, s.compressor)
        assertEquals(true, s.ready)
    }

    /** 0x2140016c там — VCU_TRAILERMODE: постоянная «2» в поездках 23.12.2026. */
    @Test
    fun oldNumberWithNewMeaningIsDropped() {
        assertEquals("EVOCAR_T t=1 0x214028c2=0", tester.toReference("EVOCAR_T t=1 $rpm=2 0x214028c2=0"))
        assertEquals("ручной номер ловли виден и сам", "EVOCAR_T $rpm=7 0x21400177=7",
            tester.toReference("EVOCAR_T 0x21400177=7", listOf("0x21400177")).let { l ->
                if ("0x21400177" in ReferenceNames.ALL) "$l 0x21400177=7" else l
            })
    }

    /** Имени нет: исходный номер, если он свободен; занят другим сигналом — «нет данных». Всё в журнале. */
    @Test
    fun missingNameKeepsIdUnlessItIsTaken() {
        val taken = CarIds.of(Names260717.TABLE - "0x21400177" + (rpm to "VCU_TRAILERMODE"))
        assertNull(taken.actual(rpm))
        assertFalse(VehicleGateway.streamIds(taken, emptyList()).contains(rpm))
        assertTrue(CarIds.describe(taken, 1300).contains("не читаем: EMS_ENGSPEED=$rpm"))
        val free = CarIds.of(Names260717.TABLE - "0x21400177" - rpm)
        assertEquals(rpm, free.actual(rpm))
        assertEquals("EVOCAR_T $rpm=900", free.toReference("EVOCAR_T $rpm=900"))
        assertTrue(CarIds.describe(free, 1300).contains("номер исходный: EMS_ENGSPEED=$rpm"))
        val other = CarIds.of(Names260717.TABLE - "0x21400177" + ("0x21600777" to "EMS_ENGSPEED"))
        assertFalse("другой тип — другой формат", other.actual(rpm) == "0x21600777")
        val onRef = CarIds.of(ReferenceNames.NAMES - rpm)
        assertTrue(onRef.same)
        assertEquals(setOf(rpm), onRef.kept)
    }

    /** Все поддерживаемые чтения, а не только обороты: ответ машины под новым номером виден под нашим. */
    @Test
    fun everyWatchedSignalIsReadByName() {
        val watched = VehicleGateway.watchIds(emptyList())
        for (id in watched) {
            val car = tester.actual(id)!!
            assertEquals(id, (Names260717.IDS + Names260717.READ_ONLY)[ReferenceNames.NAMES[id]], car)
            assertEquals("EVOCAR_T $id=3", tester.toReference("EVOCAR_T $car=3"))
        }
        assertEquals("переведено ${tester.moved.size} номеров", "переведено \\d+ номеров".toRegex().find(CarIds.describe(tester, Names260717.TABLE.size))!!.value)
    }

    @Test
    fun rpmUnderNewIdStaysOutOfCardsAndTripsUntilProven() {
        val full = VehicleGateway.parseLine(tester.toReference("EVOCAR_T t=5 0x214028c2=0 0x21400177=1180"))
        assertNull(VehicleGateway.published(full, tester, proven = false).engineRpm)
        assertNull(TripSample.of(VehicleGateway.published(full, tester, proven = false)).rpm)
        assertEquals(1180.0, VehicleGateway.published(full, tester, proven = true).engineRpm!!, 0.0)
        assertEquals("на проверенной прошивке — как раньше", 1180.0, VehicleGateway.published(full, CarIds.IDENTITY, proven = false).engineRpm!!, 0.0)
        val proof = EngineRpmProof()
        var at = 0L
        fun feed(v: Double) = proof.feed(tester.toReference("EVOCAR_T 0x21400177=$v").substringAfter('=').toDouble(), 200L.also { at += it }.let { at })
        repeat(20) { feed(0.0) }
        repeat(100) { assertFalse(feed(1200.0 + (it % 5) * 20)) }
        assertTrue((0 until 20).any { feed(0.0) })
    }

    /** Дорожная ловля слепых зон на 260717: номера из docs/ADAS-SYSTEM.md доходят до журнала под своим номером. */
    @Test
    fun blindSpotProbesReachCaptureOnTesterFirmware() {
        val table = CarIdsTest::class.java.getResource("/compat/props-260717.txt")!!.readText().lines()
            .map { it.trim().split(" ") }.filter { it.size == 3 }.associate { it[0] to it[2] }
        val ids = CarIds.of(table)
        val probe = listOf("0x214001e1", "0x214001d7", "0x214001db", "0x214001dc", "0x214001d6", "0x214001e0", "0x214001da")
        assertEquals(listOf("SRR_BSD_LCA_WARNINGREQLEFT", "BSD_LCA_WARNINGREQRIGHT", "SRR_BSD_LCA_STATE"), probe.take(3).map(table::get))
        assertTrue(VehicleGateway.streamIds(ids, probe).containsAll(probe))
        val line = "EVOCAR_T t=1" + probe.mapIndexed { i, id -> " $id=${i + 1}" }.joinToString("")
        val raw = VehicleGateway.parseLine(ids.toReference(line, probe)).raw
        probe.forEachIndexed { i, id -> assertEquals(id, i + 1.0, raw[id]) }
        // SRR_RSDS_DISPLAY: номер в коде занят MRR_AEBREQ, вручную не ловится — иначе журнал принял бы его за торможение.
        assertNull(VehicleGateway.parseLine(ids.toReference("EVOCAR_T t=1 0x214001d9=1", listOf("0x214001d9"))).raw["0x214001d9"])
    }

    @Test
    fun useReportsOnlyRealChange() {
        assertTrue(CarIds.use(Names260717.TABLE))
        assertFalse(CarIds.use(Names260717.TABLE))
        assertTrue(CarIds.use(ReferenceNames.ALL))
    }

    /** ID без имени нельзя ни проверить, ни перевести: на другой прошивке он молча значил бы чужое. */
    @Test
    fun everyIdInCodeHasReferenceName() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val id = Regex("\"(0x2[0-9a-f]{7})")
        val lost = root.walkTopDown().filter { it.extension == "kt" }
            .flatMap { f -> id.findAll(f.readText()).map { it.groupValues[1] } }.toSet() - ReferenceNames.NAMES.keys
        assertEquals(emptySet<String>(), lost)
        assertEquals(ReferenceNames.NAMES.size, ReferenceNames.NAMES.values.toSet().size)
        assertEquals("одно имя — в одном списке", ReferenceNames.ALL.size + ReferenceNames.READ_ONLY.size, ReferenceNames.NAMES.size)
    }
}
