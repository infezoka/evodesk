package com.evolute.evodeck.ui.scenario

import com.evolute.evodeck.scenario.Action
import com.evolute.evodeck.scenario.CmpOp
import com.evolute.evodeck.scenario.Condition
import com.evolute.evodeck.scenario.Rule
import com.evolute.evodeck.scenario.SignalCatalog
import com.evolute.evodeck.scenario.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Модель формы редактора сценариев: пересохранение не теряет полей правила. */
class RuleFormTest {

    /** Как «Жарко в салоне» из scenario-presets.json: условие по °C с гистерезисом правила. */
    private val hot = Rule(
        id = "preset.cabin.hot",
        name = "Жарко в салоне",
        enabled = false,
        triggers = listOf(Trigger.Threshold("0x216004b0", CmpOp.GT, 26.0, 0.5, 0L)),
        conditions = listOf(Condition.Signal("0x216004b0", CmpOp.GT, 26.0)),
        actions = listOf(Action.Notify("жарко")),
        cooldownMs = 600_000L,
        maxPerHour = 6,
        hysteresis = 0.5
    )

    @Test
    fun resaveKeepsRuleHysteresis() {
        val form = hot.toForm()
        assertNotNull(form)
        val (rule, errors) = form!!.copy(name = "Жарко, A/C").build()
        assertEquals(emptyList<String>(), errors)
        // Раньше build() не знал о гистерезисе правила и сбрасывал его в 0.
        assertEquals(hot.copy(name = "Жарко, A/C"), rule)
    }

    @Test
    fun propIdSignalIsFoundInCatalog() {
        val form = hot.toForm()!!
        // 0x216004b0 — температура в салоне (AC_INCARTEMP); ключ каталога исторически batteryTemp.
        assertEquals("batteryTemp", form.signalSpec()?.key)
        assertEquals("soc", RuleForm(signal = "soc").signalSpec()?.key)
        assertEquals(null, RuleForm(signal = "nope").signalSpec())
    }

    @Test
    fun dryRunShowsEachCatalogSignalOnce() {
        val values = mapOf(
            "speed" to 42.0,
            "0x214028c2" to 42.0,
            "soc" to Double.NaN,
            "doorLock" to 2.0,
            "0x2140045a" to 2.0,
            "0x2140dead" to 1.0
        )
        val shown = dryRunShown(values)
        assertEquals(listOf("speed", "doorLock"), shown.map { it.first.key })
        assertTrue(shown.all { (s, _) -> SignalCatalog.byKey(s.key) != null })
        // Только propId без ключа — тоже показывается под русским именем.
        assertEquals(listOf("climateAc"), dryRunShown(mapOf("0x214004bc" to 1.0)).map { it.first.key })
    }

    /** «Выключить, когда в салоне…»: число ↔ условие, у вентиляции порог в обратную сторону. */
    @Test
    fun offTemperature() {
        val cabin = com.evolute.evodeck.scenario.ScenarioFeatures.CABIN_TEMP_ID
        val f = RuleForm(name = "x", actionKind = ActionKind.FEATURE, featureId = "seat.heat.fl", featureValue = 2.0,
            triggerKind = TriggerKind.EVENT, event = com.evolute.evodeck.scenario.SystemEvent.ACC_ON)
        fun until(x: RuleForm) = (x.buildAction(ArrayList()) as Action.Feature).until
        assertEquals(null, until(f))
        assertEquals(Condition.Signal(cabin, CmpOp.GE, 26.0), until(f.copy(featureOffTemp = "26")))
        assertEquals(Condition.Signal(cabin, CmpOp.LE, 22.5), until(f.copy(featureId = "seat.vent.fl", featureOffTemp = "22,5")))
        assertEquals("у «выкл» выключать нечего", null, until(f.copy(featureValue = 0.0, featureOffTemp = "26")))
        listOf("abc", "2", "99").forEach { bad ->
            val err = ArrayList<String>()
            f.copy(featureOffTemp = bad).buildAction(err)
            assertTrue(bad, err.single().contains("от 5 до 45"))
        }
        val loaded = f.loadAction(Action.Feature("seat.heat.fl", 2.0, until = Condition.Signal(cabin, CmpOp.GE, 26.0)))
        assertEquals("26", loaded.featureOffTemp)
        // Сложное условие в число не превращается, но и не теряется.
        val hard = Condition.Any(listOf(Condition.GearP(), Condition.Signal(cabin, CmpOp.GE, 26.0)))
        val kept = f.loadAction(Action.Feature("seat.heat.fl", 2.0, until = hard))
        assertEquals("", kept.featureOffTemp)
        assertEquals(hard, until(kept))
    }

    /** Помощник и поиск музыки: предлагаются в редакторе и переживают открытие и сохранение. */
    @Test
    fun assistantAndMusicSearch() {
        listOf(ActionKind.ASSISTANT to Action.Assistant, ActionKind.MUSIC_SEARCH to Action.SearchYandexMusic).forEach { (kind, action) ->
            assertTrue(kind in ActionKind.EDITABLE)
            assertEquals(action, RuleForm(actionKind = kind).buildAction(ArrayList()))
            assertEquals(kind, RuleForm().loadAction(action).actionKind)
        }
    }
}
