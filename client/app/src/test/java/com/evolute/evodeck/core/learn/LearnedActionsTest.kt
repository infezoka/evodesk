package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.DiagBundle
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CompatProfile
import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import com.evolute.evodeck.core.compat.WriteGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Файл привязок, применение к той же прошивке и закрытая запись. */
class LearnedActionsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fw = Firmware("SW:2.29.C_260717_1452_00", mapOf("com.seres.hvac" to "2.0 (20)", "com.seres.adapter" to "1.0 (10)"))
    private val fog = LearnCatalog.byId("light.rear_fog")!!
    private val oldStatus = "0x21400440"
    private val newStatus = "0x21400451"
    private val oldRequest = "0x214002e1"
    private val newRequest = "0x214002ed"
    private val table = Names260717.TABLE

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    private fun binding(
        action: LearnAction = fog, key: String = newStatus, evidence: Evidence = Evidence.TOGGLED, at: Long = 5L, verified: Long = 6L,
        write: WriteCandidate? = WriteCandidate(WriteCandidate.PROPERTY, newRequest, "IVI_REARFOGLAMPSET", oldRequest, 2, true)
    ) = LearnedBinding(
        action.id, action.title, key, "BCM_REARFOGLAMPSTATUS", action.readId, 0.0, listOf(LearnPosition("включено", 1.0)), 0.0,
        evidence, 3L, at, verified, "1.118 (119)", write, listOf(RelatedSignal(newRequest, "IVI_REARFOGLAMPSET", 2))
    )

    private fun saved(dir: File, names: Map<String, String>, b: LearnedBinding, forFw: Firmware = fw) {
        CompatStore(dir).save(CompatProfile(fw, "1.118 (119)"))
        File(dir, CompatStore.NAMES).writeText(PropTables.names(names))
        LearnedStore(dir).save(forFw, b, 10L)
    }

    @Test
    fun fileRoundTripAndBadFilesAreRejected() {
        val book = LearnedBook(fw, 10L, mapOf(fog.id to binding(), "body.sunroof" to binding(LearnCatalog.byId("body.sunroof")!!, "0x21400460@4", Evidence.CHANGED, write = null).copy(readName = null, off = null, related = emptyList())), setOf("body.sunshade"))
        val text = book.toJson()
        assertEquals(book, LearnedBook.parse(text))
        assertTrue(text, text.contains("\"profileKey\": \"${fw.key}\"") && text.contains("\"id\":\"$newStatus\""))
        assertNull(LearnedBook.parse(text.replace("\"version\": 1", "\"version\": 2")))
        assertNull(LearnedBook.parse(text.dropLast(20)))
        assertNull(LearnedBook.parse("{}"))
        assertEquals("негодный номер отбрасывается один", setOf("body.sunroof"), LearnedBook.parse(text.replace("\"id\":\"$newStatus\"", "\"id\":\"rm -rf\""))!!.bindings.keys)
    }

    /** Та же прошивка подхватывает файл, любая другая сборка или версия пакета — нет. */
    @Test
    fun appliesOnlyToTheSameFirmware() {
        val from = tmp.newFolder()
        val file = LearnedStore(from).save(fw, binding(), 10L)
        assertEquals("learned-actions-${fw.key}.json", file.name)
        val other = tmp.newFolder()
        val store = LearnedStore(other)
        assertEquals(1, store.installShared(LearnedStore.BUNDLED, fw, listOf("мусор", file.readText())))
        assertEquals(newStatus, store.active(fw)[fog.id]!!.readKey)
        val changed = listOf(
            fw.copy(fingerprint = "SW:2.29.C_260112_1452_05"),
            fw.copy(packages = fw.packages + ("com.seres.hvac" to "2.1 (21)")),
            fw.copy(packages = fw.packages - "com.seres.hvac")
        )
        assertEquals(4, (changed + fw).map { it.shareId() }.toSet().size)
        changed.forEach { assertTrue(it.key, store.active(it).isEmpty() && LearnedStore(from).active(it).isEmpty()) }
        assertEquals(0, store.installShared(LearnedStore.BUNDLED, changed[0], listOf(file.readText())))
        assertFalse(File(other, LearnedStore.BUNDLED).exists())
    }

    @Test
    fun ownBindingWinsAndForgettingRestoresBundled() {
        val dir = tmp.newFolder()
        val store = LearnedStore(dir)
        store.installShared(LearnedStore.BUNDLED, fw, listOf(LearnedBook(fw, 1L, mapOf(fog.id to binding())).toJson()))
        store.save(fw, binding(key = "0x21400499"), 20L)
        assertEquals("0x21400499", store.active(fw)[fog.id]!!.readKey)
        // Тот же набор под прежним ключом (сменились правила проверки): второй копии не остаётся.
        File(dir, "learned-actions-000000000000.json").writeText(LearnedBook(fw, 1L, mapOf(fog.id to binding(at = 1L))).toJson())
        assertEquals("новее — важнее", "0x21400499", store.own(fw)[fog.id]!!.readKey)
        store.remove(fw, fog.id, 30L)
        assertEquals(newStatus, store.active(fw)[fog.id]!!.readKey)
        assertTrue(store.own(fw).isEmpty())
        assertTrue(dir.listFiles()!!.none { it.name.startsWith(LearnedStore.PREFIX) })
    }

    /** Чужая привязка без проверки не действует, а ответ сервера важнее вложенного в сборку. */
    @Test
    fun sharedBindingsMustBeVerified() {
        val store = LearnedStore(tmp.newFolder())
        fun file(b: LearnedBinding) = listOf(LearnedBook(fw, 1L, mapOf(fog.id to b)).toJson())
        assertEquals(0, store.installShared(LearnedStore.SERVER, fw, file(binding(verified = 0L))))
        assertEquals(1, store.installShared(LearnedStore.BUNDLED, fw, file(binding())))
        assertEquals(1, store.installShared(LearnedStore.SERVER, fw, file(binding(key = "0x21400499"))))
        assertEquals("0x21400499", store.active(fw)[fog.id]!!.readKey)
        store.save(fw, binding(key = "0x21400450", verified = 0L), 20L)
        assertEquals("своя непроверенная общую не вытесняет", "0x21400499", store.active(fw)[fog.id]!!.readKey)
        assertEquals("отозвано на сервере", 0, store.installShared(LearnedStore.SERVER, fw, emptyList()))
        assertEquals(newStatus, store.active(fw)[fog.id]!!.readKey)
    }

    /** Повторный проход: каждое положение и возврат должны дать записанное значение. */
    @Test
    fun verificationRepeatsEveryPosition() {
        val b = binding(verified = 0L, evidence = Evidence.CHANGED).copy(positions = listOf(LearnPosition("1", 1.0), LearnPosition("2", 2.0)))
        val v = LearnVerify(b)
        assertEquals(listOf("1", "2", "исходное"), v.steps.map { it.label })
        assertFalse("другое значение", v.feed(2.0))
        assertFalse("нет значения", v.feed(null))
        assertTrue(v.feed(1.0))
        assertNull("рано", v.result(9L))
        assertTrue(v.feed(2.0))
        assertFalse("не вернулось", v.feed(2.0))
        assertTrue(v.feed(0.0))
        val done = v.result(9L)!!
        assertEquals(9L, done.verifiedAtMs)
        assertEquals(Evidence.TOGGLED, done.evidence)
        assertFalse(v.feed(0.0))
        val temp = LearnVerify(b.copy(positions = listOf(LearnPosition("24 °C", 24.0))))
        assertTrue(temp.feed(24.0000001))
    }

    @Test
    fun absentActionsAreRemembered() {
        val dir = tmp.newFolder()
        val store = LearnedStore(dir)
        store.setAbsent(fw, "body.sunshade", true, 1L)
        store.save(fw, binding(), 2L)
        assertEquals(setOf("body.sunshade"), store.book(fw).absent)
        store.save(fw, binding(LearnCatalog.byId("body.sunshade")!!.copy(readId = fog.readId)), 3L)
        assertTrue("нашлось — отметка снята", store.book(fw).absent.isEmpty())
        store.setAbsent(fw, "body.hood", true, 4L)
        store.remove(fw, fog.id, 5L)
        assertEquals(setOf("body.hood"), store.book(fw).absent)
    }

    /** Код прошивки считают обе стороны: это же число — в logsrv/tests/logsrv_regress.py. */
    @Test
    fun shareIdMatchesServer() = assertEquals("933497660618022d", fw.shareId())

    /** Ответ сервера (json.dumps пишет целые без точки) разбирается приложением. */
    @Test
    fun serverAnswerIsParsed() {
        val text = """{"format": "evodeck-learned-actions", "version": 1, "firmwareId": "x", "profileKey": "abc",
            "fingerprint": "${fw.fingerprint}", "packageVersions": {"com.seres.hvac": "2.0 (20)", "com.seres.adapter": "1.0 (10)"},
            "updatedAt": 2, "absent": [], "actions": {"light.rear_fog": {"title": "\u041f\u0422\u0424", "read": {"id": "$newStatus",
            "name": null, "type": "INT32", "referenceId": null}, "values": {"before": 0, "positions": [{"label": "1", "value": 1}],
            "off": 0}, "evidence": "TOGGLED", "changedAt": 1, "confirmedAt": 2, "verifiedAt": 5, "app": "1.118",
            "writeCandidate": null, "related": []}}}"""
        val book = LearnedBook.parse(text)!!
        assertEquals(fw, book.firmware)
        assertTrue(book.bindings.getValue(fog.id).verified)
        assertEquals("ПТФ", book.bindings.getValue(fog.id).title)
    }

    @Test
    fun serverIsAskedOncePerDayAndFirmware() {
        val dir = tmp.newFolder()
        assertFalse(LearnSync.fresh(dir, fw, 100L))
        File(dir, "learned-server.checked").writeText("${fw.shareId()} 1000")
        assertTrue(LearnSync.fresh(dir, fw, 1000L + 3_600_000L))
        assertFalse(LearnSync.fresh(dir, fw, 1000L + 25 * 3_600_000L))
        assertFalse("часы ушли назад", LearnSync.fresh(dir, fw, 10L))
        assertFalse(LearnSync.fresh(dir, fw.copy(fingerprint = "x"), 2000L))
    }

    @Test
    fun nameTableAnswersFirst() {
        assertTrue(LearnedReads.overrides(listOf(binding()), table).isEmpty())
        assertTrue("человек ошибся строкой на проверенной прошивке", LearnedReads.overrides(listOf(binding()), ReferenceNames.ALL).isEmpty())
        assertEquals(mapOf(oldStatus to newStatus), LearnedReads.overrides(listOf(binding()), table - newStatus))
        assertEquals(mapOf(oldStatus to newStatus), LearnedReads.overrides(listOf(binding()), emptyMap()))
    }

    @Test
    fun doubtfulBindingsDoNotChangeReading() {
        fun none(b: LearnedBinding, names: Map<String, String> = emptyMap()) = assertTrue("$b", LearnedReads.overrides(listOf(b), names).isEmpty())
        none(binding(evidence = Evidence.CHANGED))
        none(binding(verified = 0L))
        none(binding(evidence = Evidence.NOT_RETURNED))
        none(binding(key = "0x21600451"))
        none(binding(key = "$newStatus@4"))
        none(binding().copy(action = "нет.такого"))
        none(binding(key = "0x2140044d"), (table - newStatus) + ("0x2140044d" to "BCM_LOWBEAMSTATUS"))
        assertTrue(LearnedReads.overrides(listOf(binding(), binding(LearnCatalog.byId("light.low_beam")!!)), emptyMap()).isEmpty())
    }

    /** Имя сигнала в прошивке сменилось: без обучения номер «потерян», с обучением читается. Запись закрыта. */
    @Test
    fun learnedReadIsTranslatedAndWritingStaysClosed() {
        val renamed = table - newStatus + (newStatus to "BCM_RFOG_STS_NEW")
        val dir = tmp.newFolder()
        saved(dir, renamed, binding())
        assertTrue(CarIds.load(dir))
        assertEquals(newStatus, CarIds.current.actual(oldStatus))
        assertEquals(mapOf(oldStatus to newStatus), CarIds.current.learned)
        assertEquals("EVOCAR_T $oldStatus=1", CarIds.current.toReference("EVOCAR_T $newStatus=1"))
        assertFalse(oldStatus in CarIds.current.gone || oldStatus in CarIds.current.kept)
        WriteGate.onNames(renamed)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())

        LearnedStore(dir).remove(fw, fog.id, 11L)
        assertTrue(CarIds.load(dir))
        assertTrue(CarIds.current.learned.isEmpty())
    }

    /** Таблицы нет, а поток выглядит своим: выученный переезд сам по себе закрывает запись. */
    @Test
    fun learnedMoveWithoutTableClosesWriting() {
        WriteGate.onLive(ReferenceNames.ALL.keys)
        assertNull(WriteGate.refusal())
        val dir = tmp.newFolder()
        saved(dir, emptyMap(), binding())
        assertTrue(CarIds.load(dir))
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    /** Номер прежний, имя другое: чтение возвращается, но раскладка остаётся чужой. */
    @Test
    fun sameNumberUnderNewNameDoesNotOpenWriting() {
        val names = ReferenceNames.ALL + (oldStatus to "BCM_RFOG_STS_NEW")
        val dir = tmp.newFolder()
        saved(dir, names, binding(key = oldStatus))
        CarIds.load(dir)
        assertEquals(oldStatus, CarIds.current.actual(oldStatus))
        WriteGate.onNames(names)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    @Test
    fun anotherFirmwareFileIsIgnoredByReading() {
        val dir = tmp.newFolder()
        saved(dir, table - newStatus, binding(), fw.copy(fingerprint = "другая"))
        CarIds.load(dir)
        assertTrue(CarIds.current.learned.isEmpty())
    }

    @Test
    fun writeCandidateIsOnlyARecord() {
        val access = mapOf(newRequest to 2, oldRequest to 2)
        val moved = WriteCandidate.of(fog, table, access, setOf(newRequest), WriteGate.OTHER)!!
        assertEquals(WriteCandidate(WriteCandidate.PROPERTY, newRequest, "IVI_REARFOGLAMPSET", oldRequest, 2, observed = true, confirmed = false), moved)
        assertFalse("переехавший номер не подтверждён даже при открытом предохранителе", WriteCandidate.of(fog, table, access, emptySet(), null)!!.confirmed)
        assertTrue(WriteCandidate.of(fog, ReferenceNames.ALL, access, emptySet(), null)!!.confirmed)
        assertFalse(WriteCandidate.of(fog, ReferenceNames.ALL, mapOf(oldRequest to 1), emptySet(), null)!!.confirmed)
        assertNull("имени нет — похожий номер не предлагаем", WriteCandidate.of(fog, table - newRequest, access, emptySet(), WriteGate.OTHER))
        assertNull(WriteCandidate.of(fog, emptyMap(), access, emptySet(), WriteGate.UNKNOWN))
        assertNull(WriteCandidate.of(LearnCatalog.byId("light.low_beam")!!, table, access, emptySet(), null))
        assertEquals(WriteCandidate.ADAPTER, WriteCandidate.of(LearnCatalog.byId("body.sunroof")!!, table, access, emptySet(), null)!!.kind)
    }

    /** Кандидат команды не читает никто, кроме экрана и файла, а сам пакет обучения команд не шлёт. */
    @Test
    fun learningHasNoWritePath() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val users = root.walkTopDown().filter { it.extension == "kt" && it.readText().contains("WriteCandidate") }.map { it.name }.toSet()
        assertEquals(setOf("LearnedActions.kt", "LearnRuntime.kt"), users)
        // Пишет один класс — проверка команды по кнопке; у него свои тесты (CommandTestTest, LearnedWritesTest).
        val files = File(root, "com/evolute/evodeck/core/learn").listFiles()!!
        assertEquals(setOf("CommandCheck.kt"), files.filter { it.readText().contains("CarServeLink(") }.map { it.name }.toSet())
        val code = files.filter { it.name != "CommandCheck.kt" }.joinToString("\n") { it.readText() } +
            File(root, "com/evolute/evodeck/ui/diagnostics/ActionLearnActivity.kt").readText()
        // Разовые команды — прочитать VIN и серийник, чтобы скрыть их в логах, и завершить свой процесс чтения.
        assertEquals(2, code.split(".shell(").size - 1)
        assertTrue(code.contains("adb.shell(DiagBundle.IDS_CMD)") && code.contains("it.shell(LearnProtocol.killCommand(pid))"))
        // Долгоживущая — одна: процесс, в котором команд записи нет (EvoCarServeLearnTest.learnModeCannotWrite).
        assertEquals(1, code.split("openShell(").size - 1)
        assertTrue(code.contains(".openShell(LearnProtocol.command(EvoDex.DEX))"))
        listOf("HvacDaemon.", "CarServeLink", "PlatformAdapterClient.set", "SeatCommands", "SteeringHeatCommands", "\"set ").forEach {
            assertFalse(it, code.contains(it))
        }
    }

    @Test
    fun filesGoToDiagnosticBundle() {
        val dir = tmp.newFolder()
        val f = LearnedStore(dir).save(fw, binding(), 10L)
        repeat(2) { LearnedStore(dir).saveSession("action light.rear_fog") }
        File(dir, "learned-actions-x.json.tmp").writeText("x")
        assertEquals(listOf("learned-session.txt", f.name), DiagBundle.select(dir).map { it.name })
        val text = f.readText()
        assertEquals("обезличивание файл не портит", text, DiagBundle.redact(text, listOf("LSJW74U99PZ123456"), "dev"))
    }
}
