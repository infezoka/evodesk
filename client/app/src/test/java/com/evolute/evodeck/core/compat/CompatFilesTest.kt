package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.DiagBundle
import com.evolute.evodeck.core.trip.TripResume
import com.evolute.evodeck.core.trip.TripStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** compat-values.txt и compat-symbols.txt: то, что раньше должны были собрать shell-команды пакета. */
class CompatFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Таблица строк настоящего формата: смещения, uleb128-длина, сортировка. */
    private fun dex(vararg names: String): ByteArray {
        val sorted = names.sorted()
        val data = ByteArrayOutputStream()
        val offs = sorted.map { n ->
            (0x70 + 4 * sorted.size + data.size()).also {
                if (n.length > 127) { data.write(n.length and 0x7f or 0x80); data.write(n.length shr 7) } else data.write(n.length)
                data.write(n.toByteArray()); data.write(0)
            }
        }
        val b = ByteBuffer.allocate(0x70 + 4 * sorted.size + data.size()).order(ByteOrder.LITTLE_ENDIAN)
        b.put("dex\n035\u0000".toByteArray())
        b.putInt(0x38, sorted.size).putInt(0x3C, 0x70)
        offs.forEachIndexed { i, o -> b.putInt(0x70 + 4 * i, o) }
        b.position(0x70 + 4 * sorted.size)
        b.put(data.toByteArray())
        return b.array()
    }

    private fun apk(vararg dex: ByteArray): String = tmp.newFile().also { f ->
        ZipOutputStream(f.outputStream()).use { z ->
            dex.forEachIndexed { i, d -> z.putNextEntry(ZipEntry(if (i == 0) "classes.dex" else "classes${i + 1}.dex")); z.write(d) }
        }
    }.path

    @Test
    fun wholeStringsAreFoundInAnyDex() {
        val a = apk(dex("Led/c;", "playStateMapper", "a", "x".repeat(300)), dex("currentSource", "кириллица"))
        assertEquals(setOf("Led/c;", "currentSource"), DexStrings.find(a, listOf("Led/c;", "playStateMap", "currentSource", "zzz")))
        assertNull("dex вынесен из APK — это не «НЕТ»", DexStrings.find(apk(), listOf("a")))
        assertNull(DexStrings.find(apk(ByteArray(200)), listOf("a")))
    }

    @Test
    fun symbolsAreWrittenOncePerFirmware() {
        val dir = tmp.newFolder()
        val store = CompatStore(dir)
        val p = CompatProfile(Firmware("fp", emptyMap()), "1.118 (119)")
        val want = listOf("pkg.a" to listOf("one", "two"), "pkg.b" to listOf("x"))
        assertEquals(listOf("pkg.a: нет two"), store.symbols(p, want) { n, _ -> if (n == "pkg.a") setOf("one") else error("нет пакета") })
        val text = File(dir, CompatStore.SYMBOLS).readText()
        assertTrue(text, text.contains("есть one\nНЕТ two\n=== pkg.b\nне прочитан: нет пакета\n"))
        assertNull(store.symbols(p, want) { _, _ -> error("второй раз не читаем") })
    }

    @Test
    fun valuesAreNumericNamedAndWithoutPrivateGroups() {
        val d = PropDump.parse(buildString {
            for (i in 0 until 100) append("EVOCAR_DUMP id=0x2110%04x type=x access=1 change=1\nEVOCAR_VALUE id=0x2110%04x area=0 value=SECRET\n".format(i, i))
            for ((id, v) in listOf("0x21400177" to "1180", "0x21400500" to "79161234567", "0x21400501" to "5"))
                append("EVOCAR_DUMP id=$id type=x access=1 change=1\nEVOCAR_VALUE id=$id area=0 value=$v\n")
            append("EVOCAR_DUMP_END\n")
        }, emptySet())
        val text = PropTables.values(d, mapOf("0x21400177" to "EMS_ENGSPEED", "0x21400500" to "TBOX_PHONE"))
        assertEquals("0x21400177 EMS_ENGSPEED 1 1180\n", text)
    }

    /** Рычаги, радары, багажник и предупреждения идут в пакет по имени; ключи, телефон, VIN и блоки параметров — нет. */
    @Test
    fun warningAndRadarGroupsAreAllowedByNameWithoutPrivateOnes() {
        for (n in listOf("CS_FWIPERSWTREQ", "SRR_DOW_WARNINGREQLEFT", "SRR_DOW_STATE", "SRR_BSD_LCA_WARNINGREQLEFT", "BSD_LCA_WARNINGREQRIGHT", "PLG_STATE", "WARN_A9_CHARGEPORTOPEN_ID",
            "WARN_A2_CARDOORNOTCLOSED_ID", "EPS_MODESTATUS", "VCU_DRIVEREADY", "BCM_KEYININDICATION")) assertTrue(n, PropTables.valueAllowed(n))
        for (n in listOf("WARN_A12_NOLEGALKEYDETECT_ID", "WARN_B9_KEYBATTERYLOW_ID", "WARN_C14_PHONEFORGET_ID", "WARN_PARA", "PEPS_KEYID",
            "IVI_VIN_CODE", "VCU_VIN", "BCM_VIN_1", "TBOX_PHONE", "EPS_ANGLE", "CSX_A", "XMRR_STATE", null)) assertFalse("$n", PropTables.valueAllowed(n))
    }

    /** Группы добавляют десятки строк, а не тысячи: снимок тот же, лишнего чтения машины нет. */
    @Test
    fun allWarningsFitIntoFewKilobytes() {
        val ids = (0 until 110).associate { "0x2140%04x".format(0x2800 + it) to "WARN_X${it}_LONG_ENOUGH_WARNING_NAME_ID" }
        val d = PropDump(ids.keys.associateWith { 1 }, emptyMap(), emptyMap(), ids.keys.associateWith { 1.0 })
        val text = PropTables.values(d, ids)
        assertEquals(110, text.trim().lines().size)
        assertTrue("${text.length}", text.length < 8 * 1024)
    }

    /** Процесс приборки и ранний старт потока: таблица берётся с диска, нет файла — номера как есть. */
    @Test
    fun translationLoadsFromDiskAndSurvivesMissingFile() {
        CarIds.resetForTest()
        val dir = tmp.newFolder()
        assertFalse(CarIds.load(dir))
        assertTrue(CarIds.current.same)
        File(dir, CompatStore.NAMES).writeText(PropTables.names(Names260717.TABLE))
        assertTrue(CarIds.load(dir))
        assertEquals("0x21400177", CarIds.current.actual("0x2140016c"))
        assertFalse("второй раз — без изменений", CarIds.load(dir))
        File(dir, CompatStore.NAMES).writeText("мусор")
        assertTrue(CarIds.load(dir))
        assertTrue(CarIds.current.same)
        CarIds.resetForTest()
    }

    @Test
    fun logPackageTakesNewFiles() {
        val dir = tmp.newFolder()
        val names = listOf(CompatStore.PROFILE, CompatStore.PROPS, CompatStore.NAMES, CompatStore.VALUES, CompatStore.SYMBOLS, "engine-rpm-proven-0x21400177")
        names.forEach { File(dir, it).writeText("x") }
        assertEquals(names.toSet(), DiagBundle.select(dir).map { it.name }.toSet())
    }

    @Test
    fun secondNewTripPressIsIgnoredOnlyForEmptyTrip() {
        assertTrue(TripResume.justStarted(TripStats(durationMs = 3_000)))
        assertFalse(TripResume.justStarted(TripStats(durationMs = 11_000)))
        assertFalse(TripResume.justStarted(TripStats(durationMs = 3_000, distanceKm = 0.05)))
        assertFalse(TripResume.justStarted(TripStats(durationMs = 3_000, gapMs = 60_000)))
    }
}
