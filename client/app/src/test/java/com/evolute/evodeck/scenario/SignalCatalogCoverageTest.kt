package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Гигиена каталога сигналов (docs/VEHICLE-SIGNALS.md).
 *
 * Проверяем три вещи, которые легко сломать вручную:
 * 1) у каждого ключа есть русская подпись и propId формата `0x…`;
 * 2) propId не дублируются (один id — один ключ);
 * 3) всё, что каталог разрешает читать, реально уходит в `EvoCar` (`VehicleGateway.IDS`
 *    и списки кандидатов `EngineSignals`/`RangeSignals`/`DoorSignals`, `GearMapper`).
 *
 * Тест читает исходники, потому что `IDS` приватный: публичный API ради теста не расширяем.
 */
class SignalCatalogCoverageTest {

    private val propId = Regex("^0x[0-9a-f]{8}$")
    private val anyPropId = Regex("0x[0-9a-f]{8}")
    private val latin = Regex("[A-Za-z]")

    /** Тесты Gradle идут из client/app; поддерживаем и запуск из client/. */
    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    /** ID, которые уходят в EvoCar: IDS + кандидаты + константы MapGear. */
    private val watchedIds: Set<String> by lazy {
        listOf(
            "src/main/java/com/evolute/evodeck/core/VehicleGateway.kt",
            // Номера зарядки IDS берёт отсюда константами; что они в потоке, проверяет ChargeStateTest.
            "src/main/java/com/evolute/evodeck/core/charge/ChargeState.kt",
            "src/main/java/com/evolute/evodeck/core/SignalMapStore.kt",
            "src/main/java/com/evolute/evodeck/core/RangeSignals.kt",
            "src/main/java/com/evolute/evodeck/core/DoorSignals.kt",
            "src/main/java/com/evolute/evodeck/core/GearMapper.kt"
        ).flatMap { path ->
            anyPropId.findAll(moduleFile(path).readText()).map { it.value.lowercase() }.toList()
        }.toSet()
    }

    @Test
    fun everySignalHasPropIdFormat() {
        for (spec in SignalCatalog.ALL) {
            assertTrue("${spec.key}: id «${spec.id}» не вида 0x…", propId.matches(spec.id))
        }
    }

    @Test
    fun everySignalHasRussianTitle() {
        for (spec in SignalCatalog.ALL) {
            val title = ScenarioLabels.title(spec)
            assertTrue("${spec.key}: нет русской подписи", title.isNotBlank())
            assertFalse("${spec.key}: подпись не найдена", title == "Неизвестный сигнал")
            assertFalse("${spec.key}: в подписи сырой id", title.contains("0x"))
            assertFalse(
                "${spec.key}: английский текст в подписи «$title»",
                latin.containsMatchIn(title.replace("°C", "").replace("A/C", "").replace("AUTO", ""))
            )
        }
    }

    @Test
    fun propIdsAreUnique() {
        val duplicates = SignalCatalog.ALL.groupBy { it.id.lowercase() }
            .filterValues { it.size > 1 }
            .map { (id, specs) -> "$id: ${specs.joinToString { it.key }}" }
        assertEquals("дубли propId: $duplicates", emptyList<String>(), duplicates)
    }

    @Test
    fun keysAreUnique() {
        val keys = SignalCatalog.ALL.map { it.key }
        assertEquals("ключи уникальны", keys.size, keys.distinct().size)
    }

    /** Читать можно только то, что реально подписано в EvoCar: иначе условие всегда «—». */
    @Test
    fun gatewayWatchesEveryCatalogSignal() {
        val missing = SignalCatalog.ALL
            .filter { !it.writable }
            .map { it.id.lowercase() }
            .filter { it !in watchedIds }
        assertEquals("не подписаны в VehicleGateway.IDS/кандидатах: $missing", emptyList<String>(), missing)
    }

    /** Ложные смыслы, найденные по таблице имён прошивки: правило с ними отклоняется, а не срабатывает по чужому сигналу. */
    @Test
    fun wrongMeaningsAreGone() {
        for (key in listOf("powerAlt", "engineLoad", "batteryCurrent", "temp1", "temp2", "temp3", "wirelessCharging"))
            assertFalse(key, SignalCatalog.known(key))
        for (id in listOf("0x21600473", "0x21400174", "0x21600127", "0x21400499", "0x2140030d", "0x214003b9"))
            assertFalse(id, SignalCatalog.ALL.any { it.id == id })
    }

    /** Дополнительные сигналы первичной разведки: только чтение, средний риск, подтверждённый id. */
    @Test
    fun additionalReadSignalsAreReadOnlyMediumRisk() {
        for (key in listOf("rearDefrost", "accelPos", "fuel")) {
            val spec = SignalCatalog.byKey(key) ?: error("нет $key в каталоге")
            assertFalse("$key: запись запрещена до проверки на машине", spec.writable)
            assertEquals("$key: риск средний", Risk.MEDIUM, spec.risk)
            assertTrue("$key: id есть в списке наблюдаемых", spec.id in watchedIds)
        }
    }
}
