package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CarLayout
import com.evolute.evodeck.core.compat.CompatCatalog
import com.evolute.evodeck.core.compat.Names260717
import com.evolute.evodeck.core.compat.ReferenceNames
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.scenario.CarConditions
import com.evolute.evodeck.scenario.SignalCatalog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Ожидаемые сигналы из разбора прошивок: подсказка человеку, а не право писать (docs/FIRMWARE-COMPAT.md). */
class ExpectedSignalsTest {

    private val newer = Names260717.TABLE + Names260717.ONLY_HERE.entries.associate { it.value to it.key }
    private fun act(id: String) = LearnCatalog.byId(id)!!

    /** Действие → номер в 251231, номер в 260717. */
    private val found = mapOf(
        "drive.mode" to ("0x2140015b" to "0x21400163"), "drive.power" to ("0x2140015c" to "0x21400164"),
        "drive.regen" to ("0x2140015f" to "0x21400167"), "drive.steering" to ("0x2140017e" to "0x21400189"),
        "drive.auto_hold" to ("0x214001b3" to "0x214001be"), "light.position" to ("0x21400449" to "0x2140045a"),
        "light.high_beam" to ("0x2140043d" to "0x2140044e"), "light.front_fog" to ("0x2140044d" to "0x2140045e"),
        "light.hazard" to ("0x21400461" to "0x21400472"), "light.height" to ("0x21400483" to "0x21400494"),
        "glass.mirror_fold" to ("0x21400451" to "0x21400462"), "glass.wipers" to ("0x2140017a" to "0x21400185"),
        "glass.rain_auto" to ("0x2140043b" to "0x2140044c"), "climate.temp_pass" to ("0x216004b3" to "0x216004c4"),
        "climate.sync" to ("0x214004bd" to "0x214004ce"), "body.charge_port" to ("0x2140286f" to "0x2140286f"),
        "body.sunshade" to ("0x21400471" to "0x21400482")
    )

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    @Test
    fun seventeenSignalsAreExpectedOnBothFirmwares() {
        assertEquals(17, found.size)
        for ((id, n) in found) {
            assertEquals(id, n.first, LearnNames.expected(act(id), ReferenceNames.NAMES))
            assertEquals(id, n.second, LearnNames.expected(act(id), newer))
            assertNull("$id: без таблицы имён ждать нечего", LearnNames.expected(act(id), emptyMap()))
        }
    }

    @Test
    fun signalsOfNewFirmwareAreExpectedOnlyThere() {
        for ((id, key) in mapOf("glass.front_heat" to "0x214004d4", "drive.target_soc" to "0x21400170")) {
            assertEquals(key, LearnNames.expected(act(id), newer))
            assertNull(act(id).blocked(newer))
            assertNull("$id: прежнего номера нет, гадать нечем", LearnNames.expected(act(id), ReferenceNames.NAMES))
            assertTrue(act(id).blocked(ReferenceNames.NAMES)!!.startsWith("в этой прошивке сигнала"))
            assertNull("таблицы нет — запрещать не по чему", act(id).blocked(emptyMap()))
            assertNull(act(id).readId)
            assertNull(act(id).writeId)
        }
        assertFalse("команду обогрева не подсказываем", act("glass.front_heat").hinted("IVI_FRONTWINDHEATEKEY"))
        assertFalse(act("drive.target_soc").hinted("IVI_REVSETTARGETSOC"))
    }

    @Test
    fun modesAreNamedAsInFirmware() {
        assertEquals(listOf("Только электро", "Приоритет электро", "Авто", "Приоритет топлива"), act("drive.power").positions)
        assertFalse(act("drive.power").title.contains("HEV"))
        val drive = act("drive.mode").positions
        assertTrue("Снег" in drive)
        val wet = drive.single { it.startsWith("Мокро") }
        assertTrue(wet, "4WD" in wet && "гипотеза" in wet)
        assertEquals("последним: на 2WD до него не дойдут", wet, drive.last())
        assertTrue(act("drive.mode").how.contains("4WD"))
    }

    /** В прошивке опечатка FLOD; ELECFOLD — настройка автоскладывания, а не положение зеркал. */
    @Test
    fun mirrorHintFindsPositionAndNotAutoFoldSetting() {
        val m = act("glass.mirror_fold")
        assertTrue(m.hinted("BCM_EXTERIORMIRRORFLODSTATUS"))
        assertFalse(m.hinted("BCM_EXTERIORMIRRORELECFOLDSTS"))
        for ((id, name) in mapOf("drive.power" to "VCU_VEHICLEMODE", "light.position" to "BCM_SMALLLAMPSWITCHSTATUS",
            "light.height" to "BCM_LOWBEAMHEIGHTSTATUS", "glass.front_heat" to "AC_FRONTWINDHEATESTS")) assertTrue(id, act(id).hinted(name))
        assertFalse("зажигание — не режим тяги", act("drive.power").hinted("PEPS_POWERMODE"))
    }

    @Test
    fun functionsWithoutSignalAreExplainedAndSkipped() {
        for (id in listOf("drive.one_pedal", "light.reading", "body.child_lock"))
            assertEquals(id, "в прошивке нет сигнала чтения", act(id).blocked(newer))
        for ((id, key) in mapOf("ambient.power" to "key_amb_ivi_memory_on_off", "ambient.brightness" to "key_amb_ivi_memory_bright",
            "ambient.mode" to "key_amb_ivi_memory_mode", "ambient.color" to "setting_custom_color_index")) {
            val why = act(id).blocked(emptyMap())!!
            assertTrue(why, "хранится в настройках" in why && key in why)
        }
        assertEquals(7, LearnCatalog.blocked(newer).size)
        assertEquals(9, LearnCatalog.blocked(ReferenceNames.NAMES).size)
        assertNull(LearnCatalog.custom("Массаж")!!.blocked(newer))
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val run = File(root, "com/evolute/evodeck/core/learn/LearnRuntime.kt").readText()
        assertTrue("обход", run.substringAfter("fun startTour(").take(500).contains("it.id !in blocked"))
        val start = run.substringAfter("fun start(ctx: Context, action: LearnAction)")
        assertTrue("отказ до снимков", start.indexOf("action.blocked(") in 0 until start.indexOf("Stage.BASELINE"))
    }

    // ── Запись ──────────────────────────────────────────────────────────────────────────

    /** Все номера, которые появились с этим разбором, на обеих прошивках. */
    private val added: Set<String> by lazy {
        found.values.flatMap { listOf(it.first, it.second) }.toSet() + CarConditions.IDS +
            CarConditions.IDS.map { Names260717.READ_ONLY.getValue(ReferenceNames.NAMES.getValue(it)) } + Names260717.ONLY_HERE.values
    }

    private val daemon: Set<Long> by lazy {
        val f = listOf(File("../../native/src/EvoHvacDaemon.java"), File("../native/src/EvoHvacDaemon.java")).first { it.exists() }
        Regex("0x([0-9a-f]{8})").findAll(f.readText().substringAfter("int[] ALLOWED = {").substringBefore("};"))
            .map { it.groupValues[1].toLong(16) }.toSet()
    }

    @Test
    fun expectedSignalsAreNeitherAnchorsNorCommands() {
        val names = (found.values.map { it.first } + CarConditions.IDS).toSet().map { ReferenceNames.READ_ONLY[it] ?: error("$it не в READ_ONLY") }
        assertTrue(CarLayout.ANCHORS.values.none { it in names })
        assertTrue(names.none { it.startsWith("IVI_") })
        assertEquals(ReferenceNames.ALL, CarLayout.ANCHORS)
        val reads = found.values.map { it.first }.toSet() + CarConditions.IDS
        assertTrue(reads.none { it in CarLayout.ANCHORS })
        assertTrue(CompatCatalog.SIGNALS.filter { it.write }.none { it.id in reads })
        assertTrue(LearnCatalog.ALL.mapNotNull { it.writeId }.none { it in reads })
        assertTrue("белый список демона", added.none { it.removePrefix("0x").toLong(16) in daemon })
        assertTrue(SignalCatalog.ALL.filter { it.id in CarConditions.IDS }.none { it.writable })
    }

    /** Белый список демона этой работой не менялся. */
    @Test
    fun daemonWhitelistIsUntouched() {
        assertEquals(
            setOf(0x21600285, 0x21600284, 0x21400366, 0x2140035b, 0x21400359, 0x21400362, 0x21400363, 0x21400364, 0x21400367,
                0x2140035c, 0x2140035d, 0x2140028d, 0x2140028e, 0x2140028f, 0x21400290, 0x214002b4, 0x214002b5, 0x214002b6,
                0x214002b7, 0x214002c1, 0x21400291, 0x21400289, 0x2140028a, 0x2140028b, 0x2140028c, 0x21400340, 0x21400341).map { it.toLong() }.toSet(),
            daemon
        )
    }

    /** Привязка ожидаемого сигнала меняет чтение, а не право писать. */
    @Test
    fun learnedExpectedSignalDoesNotOpenWriting() {
        val table = newer - "0x21400163"
        val b = LearnedBinding("drive.mode", "Режим езды", "0x21409030", null, "0x2140015b", 1.0,
            listOf(LearnPosition("Спорт", 2.0)), 1.0, Evidence.TOGGLED, 1L, 2L, 3L, "t", null)
        val learned = LearnedReads.overrides(listOf(b), table)
        assertEquals(mapOf("0x2140015b" to "0x21409030"), learned)
        CarIds.use(table, learned)
        WriteGate.onNames(table)
        assertEquals("0x21409030", CarIds.current.actual("0x2140015b"))
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    // ── Старые номера на 260717 ─────────────────────────────────────────────────────────

    @Test
    fun dangerousNumbersAreNeverAllowedOn260717() {
        val table = newer + Names260717.DANGEROUS
        CarIds.use(table)
        WriteGate.onNames(table)
        // Список свойств и поток «как у нас» таблицу имён не перевешивают.
        WriteGate.onProps(CarLayout.REFERENCE.toSet())
        WriteGate.onLive(CarLayout.REFERENCE.toSet())
        assertEquals(WriteGate.OTHER, WriteGate.refusal())

        val access = Names260717.DANGEROUS.keys.associateWith { 2 }
        for (a in LearnCatalog.ALL) {
            val w = WriteCandidate.of(a, table, access, Names260717.DANGEROUS.keys, WriteGate.refusal()) ?: continue
            assertFalse("${a.id}: ${w.key}", w.confirmed)
            // Команда называется только по имени: номер из таблицы опасных допустим, если он и правда её.
            if (w.kind == WriteCandidate.PROPERTY) assertEquals(a.id, a.writeName, table[w.key])
        }
        for ((id, now) in Names260717.DANGEROUS) {
            assertTrue("$id $now: читаем как состояние", LearnCatalog.ALL.none { LearnNames.expected(it, table) == id })
            assertFalse("$id в ожидаемых", id in added)
            assertFalse("$id в условиях", SignalCatalog.known(id))
            val ours = ReferenceNames.NAMES[id] ?: continue
            assertFalse("$id: было $ours, стало $now", ours == now)
            assertFalse("$id читается старым номером", CarIds.current.actual(id) == id)
        }
    }

    /** Отпирание, окна и тяга не становятся разрешены, даже если таблицы имён нет. */
    @Test
    fun withoutTableWritingStaysClosedOn260717() {
        WriteGate.onLive(Names260717.TABLE.keys)
        assertNotNull(WriteGate.refusal())
        WriteGate.resetForTest()
        assertEquals(WriteGate.UNKNOWN, WriteGate.refusal())
    }
}
