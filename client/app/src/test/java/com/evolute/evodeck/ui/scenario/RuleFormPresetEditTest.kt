package com.evolute.evodeck.ui.scenario

import com.evolute.evodeck.scenario.Action
import com.evolute.evodeck.scenario.CmpOp
import com.evolute.evodeck.scenario.Condition
import com.evolute.evodeck.scenario.Rule
import com.evolute.evodeck.scenario.ScenarioPresets
import com.evolute.evodeck.scenario.SystemEvent
import com.evolute.evodeck.scenario.Trigger
import com.evolute.evodeck.scenario.upsertRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Правка встроенных (и любых сложных) сценариев в форме: без потери данных. */
class RuleFormPresetEditTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val pack by lazy {
        ScenarioPresets.parse(moduleFile("src/main/assets/scenario-presets.json").readText())
    }

    private val complex = Rule(
        id = "preset.x",
        name = "Утро",
        enabled = true,
        triggers = listOf(
            Trigger.Event(SystemEvent.TIME, "07:30"),
            Trigger.Threshold("0x216004b0", CmpOp.LT, 5.0, 1.0, 3_000L),
            Trigger.Change("gear", 1.0, 15.0)
        ),
        conditions = listOf(Condition.GearP(), Condition.TimeRange("06:00", "09:00")),
        actions = listOf(
            Action.Feature("seat.heat.fl", 2.0),
            Action.Wait(1_500L),
            Action.Feature("climate.temp", 23.5),
            Action.Notify("готово")
        ),
        cooldownMs = 600_000L,
        maxPerHour = 3,
        hysteresis = 0.5
    )

    @Test
    fun everyPreset_opensAndResavesUnchanged() {
        pack.presets.forEach { p ->
            val (rule, errors) = p.rule.toForm().build()
            assertEquals("${p.rule.id}: $errors", emptyList<String>(), errors)
            assertEquals(p.rule.id, p.rule, rule)
        }
    }

    @Test
    fun complexRule_walkingAllItems_keepsEverything() {
        var form = complex.toForm()
        for (i in complex.triggers.indices) form = form.selectTrigger(i).also { assertEquals(emptyList<String>(), it.second) }.first
        for (i in complex.actions.indices) form = form.selectAction(i).also { assertEquals(emptyList<String>(), it.second) }.first
        assertEquals(ActionKind.NOTIFY, form.actionKind)
        val (rule, errors) = form.build()
        assertEquals(emptyList<String>(), errors)
        assertEquals(complex, rule)
    }

    @Test
    fun complexRule_editTimeAndDuration() {
        var form = complex.toForm()
        assertEquals(TriggerKind.EVENT, form.triggerKind)
        form = form.copy(eventArg = shiftTime(form.eventArg, 60))
        form = form.copy(featureDurationMs = DURATION_CHOICES_MS[2])
        form = form.selectAction(2).first
        // Уставка температуры без «выкл»: длительность не применяется.
        form = form.copy(featureDurationMs = DURATION_CHOICES_MS[1])
        val rule = form.build().first!!
        assertEquals(Trigger.Event(SystemEvent.TIME, "08:30"), rule.triggers[0])
        assertEquals(Action.Feature("seat.heat.fl", 2.0, 20 * 60_000L), rule.actions[0])
        assertEquals(Action.Feature("climate.temp", 23.5, 0L), rule.actions[2])
        assertEquals(complex.conditions, rule.conditions)
        assertEquals(complex.actions[1], rule.actions[1])
    }

    @Test
    fun addAndRemoveItems() {
        var form = complex.toForm()
        form = form.addTrigger().first
        assertEquals(3, form.triggerIndex)
        assertEquals("08:00", form.eventArg)
        form = form.copy(eventArg = "21:15")
        form = form.removeTrigger(1)
        form = form.addAction(Action.Wait(2_000L)).first
        assertEquals(ActionKind.WAIT, form.actionKind)
        form = form.copy(waitSec = "3")
        form = form.removeAction(0)
        val rule = form.build().first!!
        assertEquals(
            listOf(complex.triggers[0], complex.triggers[2], Trigger.Event(SystemEvent.TIME, "21:15")),
            rule.triggers
        )
        assertEquals(complex.actions.drop(1) + Action.Wait(3_000L), rule.actions)
    }

    @Test
    fun switchingWithInvalidCurrent_keepsFormAndReportsError() {
        val form = complex.toForm().copy(eventArg = "25:99")
        val (same, errors) = form.selectTrigger(1)
        assertTrue(errors.isNotEmpty())
        assertEquals(form, same)
        // Последний элемент не удаляется.
        val single = Rule("s", "s", true, listOf(Trigger.Event(SystemEvent.ACC_ON)), emptyList(), listOf(Action.Notify("x"))).toForm()
        assertEquals(single, single.removeTrigger(0))
        assertEquals(single, single.removeAction(0))
    }

    @Test
    fun setSignalAction_isKeptAsIs() {
        val r = complex.copy(actions = listOf(Action.SetSignal("speed", 1.0), Action.Notify("x")))
        var form = r.toForm()
        assertEquals(ActionKind.SIGNAL, form.actionKind)
        form = form.selectAction(1).first.selectAction(0).first
        assertEquals(r.actions, form.commit().first.actions)
        assertTrue(RuleForm().copy(actionKind = ActionKind.SIGNAL).build().second.any { it.contains("Запись сигнала") })
    }

    @Test
    fun editedPreset_savedWithSameId_notOverwrittenByMigration() {
        val preset = pack.presets.first { it.rule.triggers.size + it.rule.actions.size > 2 }
        // Ещё не добавлен: правится копия из пака (выключенная).
        val editable = ScenarioPresets.editable(emptyList(), preset)
        assertEquals(preset.rule, editable)
        val edited = editable.toForm().addTrigger(Trigger.Event(SystemEvent.TIME, "06:45")).first.build().first!!
        assertEquals(preset.rule.id, edited.id)
        // Сохранение = upsert по id: не добавлен — добавляется, добавлен — обновляется на месте.
        var rules = upsertRule(listOf(Rule("u", "u", true, listOf(Trigger.Event(SystemEvent.ACC_ON)), emptyList(), listOf(Action.Notify("u")))), edited)
        assertEquals(listOf("u", preset.rule.id), rules.map { it.id })
        rules = upsertRule(rules, edited.copy(enabled = true))
        assertEquals(2, rules.size)
        assertTrue(rules[1].enabled)

        assertTrue(ScenarioPresets.isModified(rules[1], pack))
        assertFalse(ScenarioPresets.isModified(preset.rule.copy(enabled = true), pack))
        val entry = ScenarioPresets.entries(rules, pack).first { it.preset.rule.id == preset.rule.id }
        assertTrue(entry.installed)
        assertTrue(entry.modified)

        val m = ScenarioPresets.migrate(rules, pack)
        assertTrue(m.updated.isEmpty())
        assertEquals(rules, m.rules)
        // Открыть установленный — правится копия пользователя, а не пак.
        assertEquals(rules[1], ScenarioPresets.editable(rules, preset))
    }

    @Test
    fun timeHelpers() {
        assertEquals("09:30", shiftTime("08:30", 60))
        assertEquals("23:55", shiftTime("00:05", -10))
        assertEquals("00:04", shiftTime("23:59", 5))
        assertEquals("08:05", shiftTime("мусор", 5))
        assertEquals("07:05", timeOf(7, 5))
        assertEquals("Бессрочно", durationChoiceTitle(0))
        assertEquals("10 минут", durationChoiceTitle(DURATION_CHOICES_MS[1]))
        assertEquals("20 минут", durationChoiceTitle(DURATION_CHOICES_MS[2]))
    }
}
