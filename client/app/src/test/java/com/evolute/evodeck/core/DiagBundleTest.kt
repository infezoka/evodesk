package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Пакет «Логи → Отправить разработчику»: выбор файлов, обрезка, обезличивание VIN. */
class DiagBundleTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val vin = "LSJW74U99PZ123456"
    private val masked = "dev-0123456789abcdef"

    @Test
    fun selectsOnlyKnownNonEmptyFilesInOrder() {
        val src = tmp.newFolder("files")
        File(src, "keeper.log").writeText("k\n")
        File(src, "journal.log").writeText("j\n")
        File(src, "boots.log").writeText("")          // пустой — пропуск
        File(src, "adb-keys").mkdirs()                 // каталог — пропуск
        File(src, "secret.prefs").writeText("x")      // не из списка — пропуск
        File(src, "vehicle.json").writeText("{}")
        val names = DiagBundle.select(src).map { it.name }
        assertEquals(listOf("journal.log", "keeper.log", "vehicle.json"), names)
    }

    @Test
    fun selectIncludesProvenRpmMarkers() {
        val src = tmp.newFolder("files3")
        File(src, "engine-rpm-proven-0x2140016c").writeText("1")
        File(src, "engine-rpm-proven-0x21400170").writeText("1")
        File(src, "engine-rpm-proven-empty").writeText("")
        val names = DiagBundle.select(src).map { it.name }
        assertEquals(listOf("engine-rpm-proven-0x2140016c", "engine-rpm-proven-0x21400170"), names)
    }

    @Test
    fun redactsRawVinJsonKeyAndVinLikeTokens() {
        val text = "vin=$vin lower=${vin.lowercase()} {\"vin\":\"XYZ\"} other LFV2A21K0P4000001 end"
        val out = DiagBundle.redact(text, listOf(vin), masked)
        assertFalse(out.contains(vin, ignoreCase = true))
        assertFalse(out.contains("LFV2A21K0P4000001"))
        assertTrue(out.contains("{\"vin\":\"$masked\"}"))
    }

    @Test
    fun doesNotMangleHashesNumbersAndShortIds() {
        val sha = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val text = "sha=$sha ts=17349512345678901 id=0x21400434 HELLOWORLDABCDEFG"
        // Короткий raw (меньше MIN_RAW_LEN) не заменяется; 17 цифр/17 букв — не VIN.
        assertEquals(text, DiagBundle.redact(text, listOf("123"), masked))
    }

    @Test
    fun largeFileKeepsTailOnly() {
        val f = tmp.newFile("big.log")
        f.writeText((1..50_000).joinToString("\n") { "line $it" })
        val tail = DiagBundle.readTail(f, max = 1_000)
        assertTrue(tail.startsWith("… обрезано"))
        assertTrue(tail.trimEnd().endsWith("line 50000"))
        assertFalse(tail.contains("line 1\n"))
        assertTrue(tail.length < 1_200)
    }

    @Test
    fun prepareCopiesRedactedFilesAndKeepsSourceIntact() {
        val src = tmp.newFolder("files2")
        val journal = File(src, "journal.log").apply { writeText("start vin $vin\n") }
        File(src, "vehicle.json").writeText("{\"speed\":0,\"vin\":\"$vin\"}")
        val out = tmp.newFolder("out")
        val extra = File(out, "system-tail.txt").apply { writeText("logcat $vin\n") }
        val files = DiagBundle.prepare(src, out, listOf(vin), masked, listOf(extra))
        assertEquals(listOf("journal.log", "vehicle.json", "system-tail.txt"), files.map { it.name })
        files.forEach {
            assertEquals(out.canonicalPath, it.parentFile!!.canonicalPath)
            assertFalse(it.readText().contains(vin))
        }
        // Исходник в files/ не трогаем.
        assertTrue(journal.readText().contains(vin))
        assertTrue(DiagBundle.describe(files).startsWith("3 файл"))
    }

    @Test
    fun extrasOverrideDiskSnapshotsWithoutDuplicates() {
        val src = tmp.newFolder("files-override")
        val trips = File(src, "trips").apply { mkdirs() }
        File(trips, "live.stats").writeText("v=2\nstartWall=1\nendWall=2\nold\n")
        File(src, "vehicle.json").writeText("{\"old\":true}")
        File(src, "journal.log").writeText("j\n")
        val out = tmp.newFolder("out-override")
        val live = File(out, "live.stats").apply { writeText("v=2\nstartWall=1\nendWall=2\nfresh\n") }
        val vehicle = File(out, "vehicle.json").apply { writeText("{\"fresh\":true}") }
        val files = DiagBundle.prepare(src, out, emptyList(), masked, listOf(live, vehicle))
        val names = files.map { it.name }
        assertEquals(names.size, names.toSet().size)
        assertEquals("свежий RAM-снимок приоритетнее диска",
            "fresh", files.first { it.name == "live.stats" }.readText().lines().first { it == "fresh" || it == "old" })
        assertEquals("{\"fresh\":true}", files.first { it.name == "vehicle.json" }.readText())
    }

    @Test
    fun extraVirtualLiveStatsOverridesMissingFile() {
        val src = tmp.newFolder("files-virtual")
        val trips = File(src, "trips").apply { mkdirs() }
        File(src, "journal.log").writeText("j\n")
        val out = tmp.newFolder("out-virtual")
        val live = File(out, "live.stats").apply { writeText("v=2\nstartWall=1\nendWall=2\n") }
        val files = DiagBundle.prepare(src, out, emptyList(), masked, listOf(live))
        assertTrue(files.any { it.name == "live.stats" && it.readText().contains("startWall=1") })
        assertFalse(File(trips, "live.stats").exists())
    }

    /** M13: VIN есть — серийник всё равно маскируется (раньше брали одно из двух). */
    @Test
    fun redactsBothVinAndSerial() {
        val serial = "a1b2c3d4e5f6"
        val ids = DiagBundle.parseIds("$vin\r\n$serial\r\n$serial\r\nevo-ids-ok\r\n")!!
        assertEquals(listOf(vin, serial), ids)
        val out = DiagBundle.redact(
            "vin=$vin sn=${serial.uppercase()} androidboot.serialno=OTHER99 x\n[ro.serialno]: [$serial]", ids, masked
        )
        assertFalse(out.contains(vin) || out.contains(serial, ignoreCase = true) || out.contains("OTHER99"))
        assertEquals("vin=$masked sn=$masked androidboot.serialno=$masked x\n[ro.serialno]: [$masked]", out)
    }

    @Test
    fun redactsUsbSerialNumberAndLuhnValidImei() {
        val imei = "356938035643809"
        val other = "123456789012345"
        assertTrue(DiagBundle.luhn(imei))
        val out = DiagBundle.redact(
            "usb 1-1: SerialNumber: MODEM123\nimei=$imei other=$other\nserialno=OTHER99\n" +
                "IMEI: 123456789012345 IMEISV: 1234567890123456 MEID: A0000012345678 Serial Number: ABC987",
            listOf(vin), masked
        )
        assertFalse(out.contains("MODEM123"))
        assertFalse(out.contains(imei))
        assertTrue(out.contains("SerialNumber: $masked"))
        assertTrue("не-Luhn число не трогаем", out.contains(other))
        assertTrue(out.contains("serialno=$masked"))
        assertTrue(out.contains("IMEI: $masked"))
        assertTrue(out.contains("IMEISV: $masked"))
        assertTrue(out.contains("MEID: $masked"))
        assertTrue(out.contains("Serial Number: $masked"))
        assertFalse(out.contains("1234567890123456"))
        assertFalse(out.contains("A0000012345678"))
        assertFalse(out.contains("ABC987"))
    }

    @Test
    fun unfinishedIdsCommandIsRejected() {
        assertEquals(null, DiagBundle.parseIds(""))
        assertEquals(null, DiagBundle.parseIds("$vin\n"))
        assertEquals(emptyList<String>(), DiagBundle.parseIds("\nunknown\nevo-ids-ok\n"))
    }

    @Test
    fun installIdIsRandomAndStable() {
        val a = tmp.newFolder("ida")
        val id = InstallId.get(a)
        assertTrue(id.matches(Regex("dev-[0-9a-f]{16}")))
        assertEquals(id, InstallId.get(a))
        assertFalse(id == InstallId.get(tmp.newFolder("idb")))
    }

    /** L2: сбой записи — ошибка для показа, а не «отправлено» пустым пакетом и не крэш. */
    @Test
    fun bundleWriteFailureReportsError() {
        val src = tmp.newFolder("files4")
        File(src, "journal.log").writeText("j\n")
        val work = File(tmp.root, "work")
        val r = DiagJob.run(work) { dir ->
            File(dir, "journal.log").mkdirs() // запись невозможна: на месте файла каталог
            DiagBundle.prepare(src, dir, emptyList(), masked)
        }
        assertTrue(r.isFailure)
        assertFalse(work.exists())
        // Каталог пакета не создаётся: на его пути файл.
        assertTrue(DiagJob.run(File(tmp.newFile("busy"), "x")) { 1 }.isFailure)
        // Пустой пакет — тоже ошибка.
        assertTrue(DiagJob.run(work) { DiagBundle.prepare(tmp.newFolder("none"), it, emptyList(), masked) }.isFailure)
    }

    /** L3: временные файлы удаляются и после успеха, и после ошибки; старые остатки — тоже. */
    @Test
    fun tempFilesAreDeletedInAllOutcomes() {
        val work = File(tmp.root, "work2")
        assertEquals(7, DiagJob.run(work) { File(it, "screen.png").writeText("x"); 7 }.getOrThrow())
        assertFalse(work.exists())
        DiagJob.run(work) { File(it, "screen.png").writeText("x"); error("сеть") }
        assertFalse(work.exists())
        val old = tmp.newFolder("logs")
        File(old, "evodeck-diag-1.txt").writeText("x")
        File(old, "evodeck-screen-1.png").writeText("x")
        File(old, "trip.csv").writeText("x")
        DiagJob.cleanLeftovers(work, old)
        assertEquals(listOf("trip.csv"), old.list()!!.toList())
    }

    /** Итоги поездок идут в пакет, сами CSV — нет, только их список. */
    @Test
    fun tripSummariesArePackedWithoutCsv() {
        val src = tmp.newFolder("files-trips")
        val trips = File(src, "trips").apply { mkdirs() }
        File(src, "journal.log").writeText("j\n")
        File(trips, "live.stats").writeText("v=2\n")
        for (i in 1..7) {
            File(trips, "trip_2026122${i}_100000.csv").writeText("secret row\n")
            if (i != 7) File(trips, "trip_2026122${i}_100000.stats").writeText("v=2\n")
        }
        val files = DiagBundle.prepare(src, tmp.newFolder("out-trips"), emptyList(), masked)
        val names = files.map { it.name }
        assertEquals(listOf("journal.log", "live.stats"), names.take(2))
        assertEquals("trip_20261226_100000.stats", names[2])
        assertEquals(DiagBundle.TRIP_STATS, names.count { it.startsWith("trip_") })
        assertTrue(names.none { it.endsWith(".csv") } && files.none { "secret row" in it.readText() })
        val meta = files.single { it.name == "trips-meta.txt" }.readText().lines()
        assertEquals("записей: 7", meta[0])
        assertTrue(meta[1], meta[1].startsWith("trip_20261227_100000.csv 11 Б") && meta[1].endsWith("БЕЗ stats"))
    }

    @Test
    fun tripDigestKeepsEngineEvidencePerMinute() {
        val src = tmp.newFolder("digest")
        val trips = File(src, "trips").apply { mkdirs() }
        fun row(t: String, rpm: Int, batt: Double, fuel: Int) = com.evolute.evodeck.core.trip.TripCsv.HEADER.split(",").joinToString(",") {
            "\"" + when (it) {
                "wall_time" -> t; "engine_rpm" -> "$rpm"; "batt_kw" -> "$batt"; "range_fuel" -> "$fuel"; "speed" -> "0.0"; "raw" -> "a=1,b=2"; else -> ""
            } + "\""
        }
        File(trips, "trip_20261223_112953.csv").writeText(listOf(
            com.evolute.evodeck.core.trip.TripCsv.HEADER,
            row("2026-12-23T12:00:01", 2, 1.5, 470), row("2026-12-23T12:00:40", 2, -8.25, 465),
            row("2026-12-23T12:01:00", 1400, 0.0, 460), "обрывок"
        ).joinToString("\n"))
        assertEquals(
            "trip_20261223_112953.csv\n" +
                "2026-12-23T12:00 speed=0 engine_rpm=2 engine_load=- batt_kw=-8.3..1.5 soc=- range_ev=- range_fuel=465\n" +
                "2026-12-23T12:01 speed=0 engine_rpm=1400 engine_load=- batt_kw=0 soc=- range_ev=- range_fuel=460\n",
            DiagBundle.tripDigest(src)
        )
        assertEquals(null, DiagBundle.tripDigest(tmp.newFolder("empty")))
    }

    /** Запись, по которой видно работу ДВС, после первой ночи уже не последняя. */
    @Test
    fun tripDigestKeepsDoubtfulOldTripAndSurvivesGarbage() {
        val src = tmp.newFolder("digest2")
        val trips = File(src, "trips").apply { mkdirs() }
        val head = "wall_time,speed,engine_rpm,range_fuel"
        fun trip(name: String, from: Int, to: Int, body: String) {
            File(trips, "$name.csv").writeText("$head\n$body")
            File(trips, "$name.stats").writeText(com.evolute.evodeck.core.trip.TripStatsCodec.fileText(
                com.evolute.evodeck.core.trip.TripStats(startWall = 1L, endWall = 2L, rangeFuelStartKm = from, rangeFuelEndKm = to)))
        }
        trip("trip_20261220_100000", 500, 500, "2026-12-20T10:00:00,0,0,500")
        trip("trip_20261223_112953", 470, 439, "2026-12-23T11:30:00,0,2,470")
        trip("trip_20261224_080000", 439, 439, "\u0000".repeat(40) + "\n2026-12-24T08:00:00,0,2,439\n2026-12-24T08:0")
        File(trips, "trip_20261225_080000.csv").writeText("")
        val text = DiagBundle.tripDigest(src)!!
        assertTrue(text, text.contains("trip_20261223_112953.csv\n2026-12-23T11:30 speed=0 engine_rpm=2"))
        assertTrue(text, text.contains("trip_20261224_080000.csv\n2026-12-24T08:00 "))
        assertFalse("обычная старая запись не нужна", text.contains("20261220"))
        assertFalse(text, text.contains("\u0000"))
    }
}
