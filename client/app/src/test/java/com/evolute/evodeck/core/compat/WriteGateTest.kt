package com.evolute.evodeck.core.compat

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Запись по ID — только на проверенной раскладке (23.12.2026: команда климата включала свет). */
class WriteGateTest {

    private val same = CarLayout.ANCHORS
    private val all = CompatCatalog.SIGNALS.map { it.id }.toSet()
    /** Чего не было у тестера: journal 16:38:31 «нет 5 из 84». */
    private val tester = all - setOf("0x21600142", "0x216004b5", "0x216004b0", "0x2140019c")

    @Before
    @After
    fun reset() {
        WriteGate.resetForTest()
        CarIds.resetForTest()
    }

    @Test
    fun closedUntilSomethingIsKnown() {
        assertEquals(WriteGate.UNKNOWN, WriteGate.refusal())
        WriteGate.onNames(emptyMap())
        WriteGate.onLive(emptySet())
        assertEquals(WriteGate.UNKNOWN, WriteGate.refusal())
    }

    @Test
    fun testerCarIsClosedByLiveStreamAlone() {
        WriteGate.onLive(tester)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        WriteGate.onProps(tester)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
    }

    @Test
    fun verifiedCarIsOpenAndOneMissingOptionIsNotAnotherLayout() {
        WriteGate.onLive(all)
        assertNull(WriteGate.refusal())
        WriteGate.onLive(all - "0x2140019c" - "0x21600142")
        assertNull(WriteGate.refusal())
    }

    @Test
    fun firmwareNameTableOutranksPresence() {
        WriteGate.onLive(all)
        // Все ID отвечают, но питание климата теперь под другим номером.
        WriteGate.onNames(same - "0x21400364" + ("0x21400364" to "IVI_AMBIENT") + ("0x21400370" to "IVI_OFFKEY"))
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        WriteGate.onNames(same)
        WriteGate.onLive(tester)
        assertNull("имена на месте — номера те же, нет лишь оборудования", WriteGate.refusal())
    }

    @Test
    fun partialTableIsNotProof() {
        assertNull(CarLayout.byNames(mapOf("0x21400149" to "VCU_GEAR")))
        assertNull(CarLayout.byNames(mapOf("0x21400001" to "X")))
        assertEquals(CarLayout.Verdict.SAME, CarLayout.byNames(same))
        assertNotNull(CarLayout.byNames(same.mapKeys { (k, _) -> "0x" + (k.removePrefix("0x").toLong(16) + 3).toString(16) }))
    }

    /** Настоящие таблицы двух прошивок (23.12.2026). Якорь с чужим именем закрыл бы запись на своей машине. */
    @Test
    fun realTablesOfBothFirmwares() {
        WriteGate.onNames(ReferenceNames.ALL)
        assertNull(WriteGate.refusal())
        assertTrue(WriteGate.describe(), WriteGate.describe().startsWith("запись в машину по ID: разрешена (имена=SAME"))
        WriteGate.onNames(Names260717.TABLE)
        WriteGate.onProps(all)
        WriteGate.onLive(all)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        assertTrue(WriteGate.describe(), WriteGate.describe().startsWith("запись в машину по ID: закрыта (имена=OTHER"))
    }

    /** Каждый якорь проверяется отдельно: ошибка в любом закрыла бы запись на своей машине, как в 1.117. */
    @Test
    fun everyAnchorIsExactAndEachMoveIsNoticed() {
        val ref = ReferenceNames.ALL
        assertTrue("якорей ${CarLayout.ANCHORS.size}", CarLayout.ANCHORS.size >= 111)
        assertEquals(ref, CarLayout.ANCHORS)
        assertEquals(ref.values.toSet(), Names260717.IDS.keys)
        ref.forEach { (id, n) ->
            val moved = ref - id + ("0x21409999" to n)
            assertEquals(n, CarLayout.Verdict.OTHER, CarLayout.byNames(moved))
            assertEquals("$n: номер занят другим", CarLayout.Verdict.OTHER, CarLayout.byNames(ref + (id to "X_OTHER")))
        }
        assertEquals("IVI_VOICECTRLTAILGATEVALID — не TAILGATE", CarLayout.Verdict.SAME,
            CarLayout.byNames(ref + ("0x21400294" to "IVI_VOICECTRLTAILGATEVALID") + ("0x21400293" to "IVI_VOICECTRLTAILGATE")))
        CompatCatalog.SIGNALS.filter { it.write }.forEach { assertTrue("команда ${it.id} без якоря", it.id in CarLayout.ANCHORS) }
    }

    /** Сигналы только для показа на решение о записи не влияют ни в одну сторону. */
    @Test
    fun readOnlyNamesNeitherOpenNorCloseWriting() {
        val (id, name) = ReferenceNames.READ_ONLY.entries.first { it.key.startsWith("0x2160") }
        val shifted = ReferenceNames.NAMES - id + ("0x21600999" to name)
        CarIds.use(shifted)
        assertEquals("читаем под новым номером", "0x21600999", CarIds.current.actual(id))
        WriteGate.onNames(shifted)
        assertNull(WriteGate.refusal())
        CarIds.use(Names260717.TABLE)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        assertTrue(CompatCatalog.SIGNALS.filter { it.write }.none { it.id in ReferenceNames.READ_ONLY })
    }

    /** Поток с переводом номеров выглядит как у проверенной машины — разрешением это не является. */
    @Test
    fun translatedReadingNeverOpensWriting() {
        CarIds.use(Names260717.TABLE)
        WriteGate.onLive(all)
        assertEquals(WriteGate.OTHER, WriteGate.refusal())
        CarIds.resetForTest()
        assertNull(WriteGate.refusal())
    }

    /** Новый путь записи в обход предохранителя должен провалить тест. */
    @Test
    fun everyWritePathAsksTheGate() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        fun src(p: String) = File(root, "com/evolute/evodeck/$p").readText()
        // Строка с номером из кода доходит до обмена только через предохранитель; выученная уходит раньше и другой функцией.
        val daemon = src("core/climate/HvacDaemon.kt")
        assertTrue(daemon.substringAfter("fun send(line: String): Reply {").substringBefore("\n    }").let {
            it.indexOf("WriteGate.refusal()?.let") in 0 until it.indexOf("exchange(line") && it.contains("LearnedCommands.route(ctx, line)")
        })
        assertEquals("обмен зовут send, sendLearned (дважды) и объявление номера", 4, Regex("(?<!fun )exchange\\(").findAll(daemon).count())
        assertEquals("объявляют sendLearned и prepare", listOf("cmd.bind", "line"),
            Regex("(?<![.\\w])(?<!fun )declare\\(([\\w.]+)\\)").findAll(daemon).map { it.groupValues[1] }.toList())
        assertTrue("будит демон только чтением", daemon.contains("{ synchronized(this) { tcp(\"g\") } })"))
        fun users(re: String) = root.walkTopDown().filter { it.extension == "kt" && Regex(re).containsMatchIn(it.readText()) }.map { it.name }.toSet()
        assertEquals("своё соединение с демоном есть только у проверки", setOf("HvacDaemon.kt", "CommandCheck.kt"), users("(?<!class )HvacDaemonClient\\("))
        assertEquals(setOf("HvacDaemon.kt"), users("sendLearned\\("))
        val sends = users("(?<!class )LearnedSend(\\.of)?\\(")
        assertEquals("номер попадает в строку только из белого списка", setOf("DynamicWritePolicy.kt", "CommandCheck.kt"), sends)
        assertTrue(src("core/climate/CarPropClimateTransport.kt").substringAfter("private fun legacySet(").take(400).contains("WriteGate.refusal()"))
        assertTrue(src("core/fogbrake/CarServeLink.kt").substringAfter("fun set(on: Boolean) {").take(300).contains("WriteGate.refusal()"))
        val writers = root.walkTopDown().filter { it.extension == "kt" }
            .filter { f -> f.readLines().any { l -> !l.trimStart().startsWith("*") && !l.trimStart().startsWith("//") &&
                (l.contains("\"evo-car.sh\"") || l.contains("EvoCar serve\"") || l.contains("EvoCar set")) } }
            .map { it.name }.toSet()
        assertEquals(setOf("CarPropClimateTransport.kt", "CarServeLink.kt"), writers)
    }

    /** 260717 — только чтение: команды адаптеру по имени ключа тоже закрыты, яркость экранов — нет. */
    @Test
    fun adapterCommandsFollowTheGate() {
        val car = listOf(
            "ID_VCH_DRIVER_DOOR_LOCK_STATUS", "ID_VCH_ROOF_POSITION", "ID_VCH_ROOF_SUNSHADER_OPEN",
            "ID_VCH_WIN_POSITION_FL", "ID_SETTING_DRIVE_MODE", "ID_VCH_POWER_MODE"
        )
        val screens = listOf("ID_SETTING_LIGHT_IVI", "ID_IC_BRIGHTNESS")
        car.forEach { assertEquals("ещё не проверено", WriteGate.UNKNOWN, WriteGate.adapterRefusal(it)) }
        WriteGate.onNames(Names260717.TABLE)
        car.forEach { assertEquals(it, WriteGate.OTHER, WriteGate.adapterRefusal(it)) }
        screens.forEach { assertNull(it, WriteGate.adapterRefusal(it)) }
        WriteGate.onNames(ReferenceNames.ALL)
        (car + screens).forEach { assertNull("251231: $it", WriteGate.adapterRefusal(it)) }
    }

    /** Все записи адаптеру идут через один `set` с проверкой; команды с сервера проверяются отдельно. */
    @Test
    fun noWaysAroundTheGate() {
        val root = listOf("src/main/java", "app/src/main/java").map { java.io.File(it) }.first { it.exists() }
        val client = root.walk().first { it.name == "PlatformAdapterClient.kt" }.readText()
        assertTrue(client.substringAfter("fun set(").substringBefore("transact(b, TX_SET").contains("WriteGate.adapterRefusal(key)?.let"))
        assertEquals("запись только в set", 1, Regex("transact\\(b, TX_SET").findAll(client).count())
        val voice = root.walk().first { it.name == "VoiceCommandRegistry.kt" }.readText()
        assertTrue(voice.indexOf("WriteGate.refusal()") in 0 until voice.indexOf("\"evo-adapter.sh\""))
    }
}
