package com.evolute.evodeck.core.compat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Профиль совместимости с прошивкой: причины отказа, разбор списка свойств, смена прошивки. */
class CompatProfileTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fuel = "0x214028c3"
    private val gear = "0x21400149"
    private val setpoint = "0x21600285"
    private val known = CompatCatalog.SIGNALS.map { it.id }.toSet()

    private fun fw(build: String = "291", media: String = "6649") =
        Firmware("SAI_OS/F515/F515:11/RQ3A.211001.002/$build:user/test-keys", mapOf("com.seres.media.listen" to media))

    private fun need(id: String) = CompatCatalog.SIGNALS.first { it.id == id }

    /** Полный dump: все наши ID, кроме [skip], и чужие свойства с непубличными значениями. */
    private fun dump(skip: Set<String> = emptySet(), extra: String = "", end: Boolean = true) = buildString {
        for (n in CompatCatalog.SIGNALS) if (n.id !in skip) {
            append("EVOCAR_DUMP id=${n.id} type=class java.lang.Integer access=${if (n.write) 2 else 1} change=1 min=0 max=0 areas=[0]\n")
            append(if (n.write) "EVOCAR_VALUE_ERROR id=${n.id} area=0 ServiceSpecificException: ACCESS_DENIED\n" else "EVOCAR_VALUE id=${n.id} area=0 value=1\n")
        }
        for (i in 0 until 120) {
            val id = "0x2110%04x".format(i)
            append("EVOCAR_DUMP id=$id type=class java.lang.String access=1 change=1 min=0 max=0 areas=[0]\nEVOCAR_VALUE id=$id area=0 value=SECRET$i\n")
        }
        append(extra)
        if (end) append("EVOCAR_DUMP_END\n")
    }

    private fun parse(text: String) = PropDump.parse(text, known)
    private fun fails(text: String): String = runCatching { parse(text) }.exceptionOrNull()?.message ?: error("должно отклоняться")

    @Test
    fun keyChangesWithBuildAndPackageButNotWithOrder() {
        assertEquals(fw().key, fw().key)
        assertNotEquals(fw().key, fw(build = "292").key)
        assertNotEquals(fw().key, fw(media = "6700").key)
        val a = Firmware("f", linkedMapOf("a" to "1", "b" to "2"))
        assertEquals(a.key, Firmware("f", linkedMapOf("b" to "2", "a" to "1")).key)
        assertEquals(listOf("com.seres.media.listen 6649 → 6700"), fw(media = "6700").changesFrom(fw()))
    }

    @Test
    fun brokenOrShortDumpIsNeverReadAsMissingSignals() {
        assertTrue(fails(dump(end = false)).contains("оборван"))
        assertTrue(fails("EVOCAR_FAIL DeadObjectException: null\n").contains("DeadObject"))
        assertTrue(fails("EVOCAR_DUMP id=0x21400149 access=1\nEVOCAR_DUMP_END\n").contains("только 1"))
        assertTrue(fails("").contains("оборван"))
    }

    @Test
    fun eachReasonIsTold() {
        val names = mapOf("0x21400777" to "VCU_GEAR")
        val d = PropDump(
            mapOf("0x21400529" to 1, "0x214028c2" to 1, setpoint to 1, "0x21400364" to 3, "0x21600102" to 1, "0x21400777" to 1),
            mapOf("0x21600102" to 15.0), mapOf("0x21400529" to "ServiceSpecificException: code 4 (ACCESS_DENIED)")
        )
        val r = SignalCheck.all(d, setOf(fuel), emptyMap(), names).associateBy { it.need.id }
        fun s(id: String) = r.getValue(id).state
        assertEquals("живой поток важнее списка", SignalState.OK, s(fuel))
        assertEquals(SignalState.OK, s("0x21600102"))
        assertEquals(SignalState.DENIED, s("0x21400529"))
        assertEquals(SignalState.SILENT, s("0x214028c2"))
        assertEquals("команда без права записи", SignalState.ACCESS, s(setpoint))
        assertEquals(SignalState.OK, s("0x21400364"))
        assertEquals("переехал: проверен новый номер, значения нет", SignalState.SILENT, s(gear))
        assertEquals("VCU_GEAR = 0x21400777", r.getValue(gear).detail)
        assertEquals(SignalState.ABSENT, s("0x216004b5"))
        assertEquals("не читали — не знаем", SignalState.UNKNOWN, SignalCheck.classify(need(gear), null, emptySet(), null, emptyMap()).state)
    }

    @Test
    fun oldFirmwareNameWinsOverBuiltIn() {
        val d = PropDump(mapOf("0x21400001" to 1), emptyMap(), emptyMap())
        val r = SignalCheck.all(d, emptySet(), mapOf(fuel to "FUEL_REMAINING"), mapOf("0x21400001" to "FUEL_REMAINING"))
        r.first { it.need.id == fuel }.let {
            assertEquals("нашёлся под новым номером, но значения пока нет", SignalState.SILENT, it.state)
            assertEquals("FUEL_REMAINING = 0x21400001", it.detail)
        }
    }

    /** Перенумерация: старый ID жив и отвечает, но это уже другой сигнал. */
    @Test
    fun liveIdWithAnotherNameIsNotOk() {
        val d = PropDump(mapOf(gear to 1, fuel to 1, setpoint to 2), mapOf(gear to 1.0, fuel to 1.0), emptyMap())
        val old = mapOf(gear to "VCU_GEAR", fuel to "FUEL_REMAINING", setpoint to "IVI_VOICESETRIGHTZONETEMP")
        val now = mapOf(gear to "VCU_OTHER", "0x21400150" to "VCU_GEAR", fuel to "OIL_TEMP", setpoint to "IVI_SEAT")
        val r = SignalCheck.all(d, setOf(gear, fuel), old, now).associateBy { it.need.id }
        assertEquals("новый номер читается, но его в списке нет", SignalState.ABSENT, r.getValue(gear).state)
        assertEquals(SignalState.REUSED, r.getValue(fuel).state)
        assertEquals("был FUEL_REMAINING, стал OIL_TEMP", r.getValue(fuel).detail)
        assertEquals("команда в чужой ID — тоже не «есть»", SignalState.REUSED, r.getValue(setpoint).state)
    }

    @Test
    fun aliasesDoNotLookLikeRenumbering() {
        val old = mapOf(gear to "GEAR_A|VCU_GEAR")
        assertEquals(emptyList<String>(), PropTables.moved(old, mapOf(gear to "VCU_GEAR")))
        assertEquals(listOf("GEAR_A $gear → 0x21400150"), PropTables.moved(old, mapOf("0x21400150" to "GEAR_A|VCU_GEAR")))
        val back = PropTables.parseNames(PropTables.names(old))
        assertEquals(old, back)
    }

    @Test
    fun sameFirmwareKeepsNameTableWhenApkIsNotReadable() {
        val store = CompatStore(tmp.newFolder("k"))
        store.sync(fw(), "a") { mapOf(fuel to "FUEL_REMAINING") }
        store.sync(fw(), "a") { error("APK занят") }
        assertEquals(mapOf(fuel to "FUEL_REMAINING"), store.names())
    }

    @Test
    fun problemsNameTheFeatureAndTheId() {
        val store = CompatStore(tmp.newFolder("p"))
        val (p, _) = store.sync(fw(), "1.117 (118)") { emptyMap() }
        assertEquals("до проверки ничего не утверждаем", emptyList<String>(), p.problems)
        val (next, log) = store.apply(p, parse(dump(skip = setOf(fuel, "0x216004b5", "0x21400434"))), emptySet(), 5L)
        assertTrue(next.problems.contains("уровень топлива: машина не отдаёт — $fuel"))
        assertTrue(next.problems.any { it.startsWith("климат: уставка на карточке: машина не отдаёт") })
        assertFalse("передача есть по второму ID", next.problems.any { it.startsWith("передача") })
        assertFalse(next.problems.any { it.startsWith("климат: команды") })
        assertTrue(log.any { it == "недоступно — уровень топлива: машина не отдаёт — $fuel" })
    }

    @Test
    fun profileSurvivesRestartAndKeepsForeignValuesOut() {
        val dir = tmp.newFolder("r")
        val store = CompatStore(dir)
        val (p, first) = store.sync(fw(), "1.117 (118)") { mapOf(gear to "VCU_GEAR") }
        assertTrue(first.any { it.contains("профиль прошивки ${fw().key}") })
        val (next, _) = store.apply(p, parse(dump(skip = setOf(fuel))), emptySet(), 7L)
        val (again, log) = CompatStore(dir).sync(fw(), "1.118 (119)") { error("та же прошивка — таблицу не читаем") }
        assertEquals(next.copy(app = "1.118 (119)"), again)
        assertEquals(1, log.size)
        assertTrue(log[0].startsWith("прошивка прежняя"))
        dir.listFiles()!!.forEach { assertFalse(it.name, it.readText().contains("SECRET")) }
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun firmwareUpdateRechecksAndFindsMovedId() {
        val dir = tmp.newFolder("u")
        val store = CompatStore(dir)
        val (p, _) = store.sync(fw(), "a") { mapOf(gear to "VCU_GEAR", fuel to "FUEL_REMAINING") }
        store.apply(p, parse(dump()), emptySet(), 7L)

        val newFw = fw(build = "305")
        val (q, log) = store.sync(newFw, "a") { mapOf(gear to "VCU_GEAR", "0x21600999" to "FUEL_REMAINING") }
        assertEquals(0L, q.probedAt)
        assertTrue(q.states.isEmpty())
        assertTrue(log.any { it.startsWith("прошивка изменилась") && it.contains("/291:") && it.contains("/305:") })
        assertTrue(log.any { it.contains("FUEL_REMAINING $fuel → 0x21600999") })
        // Перезапуск до проверки: имена прошлой прошивки не потеряны.
        val (q2, _) = CompatStore(dir).sync(newFw, "a") { mapOf(gear to "VCU_GEAR", "0x21600999" to "FUEL_REMAINING") }
        val extra = "EVOCAR_DUMP id=0x21600999 type=x access=1 change=1\nEVOCAR_VALUE id=0x21600999 area=0 value=50.0\n"
        val (done, log2) = store.apply(q2, parse(dump(skip = setOf(fuel), extra = extra)), emptySet(), 9L)
        assertEquals(SignalState.OK, done.states.getValue(fuel).first)
        assertEquals("FUEL_REMAINING = 0x21600999", done.states.getValue(fuel).second)
        assertTrue(log2.contains("против прошлой прошивки: пропало 1, появилось 1"))
    }

    @Test
    fun missingNameTableKeepsOldNamesForNextTime() {
        val dir = tmp.newFolder("n")
        val store = CompatStore(dir)
        store.sync(fw(), "a") { mapOf(fuel to "FUEL_REMAINING") }
        store.sync(fw(build = "305"), "a") { emptyMap() }
        store.sync(fw(build = "306"), "a") { emptyMap() }
        assertEquals(mapOf(fuel to "FUEL_REMAINING"), store.oldNames())
    }

    @Test
    fun failureKeepsPreviousResult() {
        val store = CompatStore(tmp.newFolder("f"))
        val (p, _) = store.sync(fw(), "a") { emptyMap() }
        val (ok, _) = store.apply(p, parse(dump(skip = setOf(fuel))), emptySet(), 7L)
        store.fail(ok, "CarService\tне\nответил")
        val back = store.profile()!!
        assertEquals(ok.states, back.states)
        assertEquals("CarService не ответил", back.error)
    }

    @Test
    fun damagedOrOtherRevisionProfileIsNotTrusted() {
        assertNull(CompatProfile.parse(""))
        assertNull(CompatProfile.parse("мусор\nкакой-то"))
        val text = CompatProfile(fw(), "a", 5L, 1300, "", mapOf(fuel to (SignalState.ABSENT to ""))).toText()
        assertEquals(SignalState.ABSENT, CompatProfile.parse(text)!!.states.getValue(fuel).first)
        val other = CompatProfile.parse(text.replace(fw().key, "000000000000"))!!
        assertEquals(fw(), other.firmware)
        assertTrue(other.states.isEmpty())
        assertEquals(0L, other.probedAt)
    }

    @Test
    fun catalogIsConsistent() {
        assertEquals(CompatCatalog.SIGNALS.size, known.size)
        CompatCatalog.FEATURES.forEach { f -> assertTrue(f.title, f.ids.isNotEmpty() && known.containsAll(f.ids)) }
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml")).first { it.exists() }.readText()
        val queries = manifest.substringAfter("<queries>").substringBefore("</queries>")
        Firmware.PACKAGES.forEach { assertTrue("$it нет в <queries>", queries.contains("<package android:name=\"$it\" />")) }
        val text = PropTables.props(mapOf("0x214028c2" to 1, "0x214002e1" to 2))
        assertEquals("214002e1:2 214028c2:1\n", text)
        assertEquals(mapOf("0x214002e1" to 2, "0x214028c2" to 1), PropTables.parseProps(text))
    }

    @Suppress("unused")
    private object Table {
        const val VCU_GEAR = 0x21400149
        const val A_GEAR = 0x21400149
        const val SYSTEM_PROP = 0x11400400
        const val TITLE = "x"
    }

    @Test
    fun vendorTableReadsOnlyVendorConstants() {
        assertEquals(mapOf(gear to "A_GEAR|VCU_GEAR"), VendorTable.read(Table::class.java))
    }
}
