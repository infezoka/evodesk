package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Пак готовых сценариев: валидность, выключенность, метки, установка без дублей. */
class ScenarioPresetsTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val pack: ScenarioPresetPack by lazy {
        ScenarioPresets.parse(moduleFile("src/main/assets/scenario-presets.json").readText())
    }

    @Test
    fun pack_hasEightToSixteenValidUniquePresets() {
        assertTrue("сценариев ${pack.presets.size}", pack.presets.size in 8..16)
        val ids = pack.presets.map { it.rule.id }
        assertEquals("id уникальны", ids.size, ids.distinct().size)
        pack.presets.forEach { p ->
            assertTrue("${p.rule.id}: пустое имя", p.rule.name.isNotBlank())
            assertTrue("${p.rule.id}: пустое описание", p.description.isNotBlank())
            assertTrue(
                "${p.rule.id}: ${RuleValidator.validate(p.rule)}",
                RuleValidator.validate(p.rule).isEmpty()
            )
        }
    }

    @Test
    fun pack_allDisabledByDefault() {
        assertTrue("пак нельзя активировать случайно", pack.presets.all { !it.rule.enabled })
        assertTrue("merge тоже добавляет выключенными", ScenarioPresets.merge(emptyList(), pack).none { it.enabled })
    }

    @Test
    fun pack_actionsExistInFeatureCatalog() {
        pack.presets.flatMap { it.rule.actions }.forEach { a ->
            if (a is Action.Feature) assertNotNull("${a.feature} нет в каталоге", ScenarioFeatures.byId(a.feature))
        }
    }

    /** Значения действий готовых сценариев — из каталога (вид функции и допустимое значение). */
    @Test
    fun pack_featureValuesAreAcceptedByCatalog() {
        pack.presets.flatMap { it.rule.actions }.filterIsInstance<Action.Feature>().forEach { a ->
            val f = ScenarioFeatures.byId(a.feature)!!
            assertTrue("${a.feature}=${a.value} нет в каталоге", ScenarioFeatures.accepts(f, a.value))
            if (f.id == ScenarioFeatures.AIRFLOW) {
                assertNotNull(
                    "${a.feature}=${a.value}: режим не выставляется",
                    com.evolute.evodeck.core.climate.CarPropTransport.airflowLines(a.value.toInt().toString())
                )
            }
        }
    }

    /** «Утром — обдув стекла»: значение 1 = «включить», при включённом обдуве — без нажатия. */
    @Test
    fun pack_morningDefrostMeansTurnOn() {
        val rule = pack.byId("preset.morning.defrost")!!.rule
        val a = rule.actions.filterIsInstance<Action.Feature>().single { it.feature == ScenarioFeatures.DEFROST }
        assertTrue(ScenarioFeatures.wantOn(a.value))
        assertEquals(
            ScenarioFeatures.ToggleDecision.SKIP,
            ScenarioFeatures.toggleDecision(current = true, want = ScenarioFeatures.wantOn(a.value))
        )
        assertEquals(
            ScenarioFeatures.ToggleDecision.PRESS,
            ScenarioFeatures.toggleDecision(current = false, want = ScenarioFeatures.wantOn(a.value))
        )
    }

    @Test
    fun pack_conditionsUseKnownSignals() {
        pack.presets.flatMap { it.rule.conditions }.flatMap { it.signals() }.forEach {
            assertTrue("неизвестный сигнал '$it'", SignalCatalog.known(it))
        }
        pack.presets.flatMap { it.rule.triggers }.mapNotNull { it.signalKey }.forEach {
            assertTrue("неизвестный триггер '$it'", SignalCatalog.known(it))
        }
    }

    @Test
    fun pack_hasVerifiedAndUnverifiedMarks() {
        assertTrue("нужен хотя бы один непроверенный", pack.presets.any { !it.verified })
        assertTrue("нужен хотя бы один проверенный", pack.presets.any { it.verified })
        val defrost = pack.byId("preset.morning.defrost")
        assertNotNull(defrost)
        assertTrue(defrost!!.verified)
        assertFalse(pack.byId("preset.lock.close")!!.verified)
    }

    @Test
    fun pack_usesExpectedTwelveCommands() {
        val lock = pack.byId("preset.lock.close")!!.rule
        val features = lock.actions.filterIsInstance<Action.Feature>().map { it.feature }
        // Окна машина закрывает сама — пресет закрывает только люк (если открыт) и шторку.
        assertEquals(listOf("sunroof.close_if_open", "sunshade.close"), features)
        val driverHeat = pack.byId("preset.seat.heat.driver")!!.rule
        assertTrue(
            driverHeat.actions.contains(
                Action.Feature("seat.heat.fl", 2.0, until = Condition.Signal("0x216004b0", CmpOp.GE, 26.0))
            )
        )
        assertTrue(
            driverHeat.conditions.single() is Condition.All
        )
    }

    @Test
    fun merge_skipsExistingIdsAndKeepsUserRule() {
        val userRule = pack.rules.first().copy(name = "моё правило", enabled = true, actions = listOf(Action.Notify("x")))
        val merged = ScenarioPresets.merge(listOf(userRule), pack)
        assertEquals(pack.presets.size, merged.size)
        assertEquals("правило пользователя не перезаписано", userRule, merged.first())
        assertTrue("остальные выключены", merged.drop(1).none { it.enabled })
    }

    @Test
    fun merge_isIdempotentWithoutDuplicates() {
        val once = ScenarioPresets.merge(emptyList(), pack)
        val twice = ScenarioPresets.merge(once, pack)
        assertEquals("повторная установка ничего не добавляет", once, twice)
        assertEquals("id не дублируются", once.size, once.map { it.id }.distinct().size)
    }

    @Test
    fun entries_markInstalledAndPreservePackOrder() {
        val installedRules = pack.presets.take(2).map { it.rule }
        val entries = ScenarioPresets.entries(installedRules, pack)
        assertEquals(pack.presets.size, entries.size)
        assertEquals(pack.presets.map { it.rule.id }, entries.map { it.preset.rule.id })
        assertTrue("первые два отмечены добавленными", entries.take(2).all { it.installed })
        assertTrue("остальные — нет", entries.drop(2).none { it.installed })
        assertTrue("новые пресеты выключены", entries.drop(2).all { !it.preset.rule.enabled })
    }

    @Test
    fun entries_withoutRulesAddNothingInstalled() {
        assertTrue(ScenarioPresets.entries(emptyList(), pack).none { it.installed })
    }

    @Test
    fun pack_descriptionsHaveNoRawPropertyIds() {
        pack.presets.forEach {
            assertFalse(
                "${it.rule.id}: описание показывает сырой id: ${it.description}",
                it.description.contains("0x", ignoreCase = true)
            )
        }
    }

    @Test
    fun pack_titlesAndDescriptionsAreRussian() {
        pack.presets.forEach {
            val text = (it.rule.name + " " + it.description)
                .replace("EvoDeck", "")
                .replace("°C", "")
                .replace("A/C", "")
                .replace("P", "")
            assertTrue(
                "${it.rule.id}: латиница в названии/описании: $text",
                !Regex("[A-Za-z]").containsMatchIn(text)
            )
        }
    }

    @Test
    fun parse_rejectsBrokenPreset() {
        val broken = """{"schemaVersion":2,"presets":[{"id":"bad","description":"d","verified":false}],
            "rules":[{"id":"bad","triggers":[{"type":"event","kind":"READY"}],
            "actions":[{"type":"feature","feature":"warp.drive","value":1}]}]}"""
        try {
            ScenarioPresets.parse(broken)
            throw AssertionError("ожидалась ошибка валидации пака")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("bad"))
        }
    }
}
