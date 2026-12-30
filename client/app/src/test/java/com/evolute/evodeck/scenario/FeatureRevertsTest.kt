package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

/** «Включить на 10/20 минут»: модель, JSON, валидатор и отложенный возврат. */
class FeatureRevertsTest {

    private val min10 = 10 * 60_000L
    private val min20 = 20 * 60_000L

    private fun f(id: String) = ScenarioFeatures.byId(id)!!

    @Test
    fun revertValue_onlyForFeaturesWithOff() {
        assertEquals(0.0, ScenarioFeatures.revertValue(f("seat.heat.fl"), 2.0)!!, 0.0)
        assertEquals(0.0, ScenarioFeatures.revertValue(f("seat.vent.fr"), 3.0)!!, 0.0)
        assertEquals(0.0, ScenarioFeatures.revertValue(f(ScenarioFeatures.DEFROST), 1.0)!!, 0.0)
        // Уже «выкл» — возвращать нечего.
        assertNull(ScenarioFeatures.revertValue(f("seat.heat.fl"), 0.0))
        // Нажатия, уставка, окна — без автоматического возврата.
        assertNull(ScenarioFeatures.revertValue(f("climate.ac"), 1.0))
        assertNull(ScenarioFeatures.revertValue(f("climate.temp"), 22.0))
        assertNull(ScenarioFeatures.revertValue(f("window.fl"), 1.0))
        assertFalse(ScenarioFeatures.supportsDuration(f("climate.fan_up"), 1.0))
        assertTrue(ScenarioFeatures.supportsDuration(f("seat.heat.fl"), 1.0))
    }

    @Test
    fun json_roundTripWithDuration_andOldFilesStillRead() {
        val rule = Rule(
            "r1", "Подогрев на 10 минут", true,
            listOf(Trigger.Event(SystemEvent.TIME, "07:30")), emptyList(),
            listOf(Action.Feature("seat.heat.fl", 2.0, min10), Action.Feature("seat.vent.fl", 1.0))
        )
        val json = RuleStore.encode(listOf(rule))
        assertTrue(json, json.contains("\"durationSec\":600"))
        // Бессрочное действие поле не пишет — файл совместим со старыми сборками.
        assertEquals(1, Regex("durationSec").findAll(json).count())
        assertEquals(listOf(rule), RuleStore.decode(json))

        val old = """{"schemaVersion":2,"rules":[{"id":"o","name":"o","triggers":[{"type":"event","kind":"ACC_ON"}],
            "actions":[{"type":"feature","feature":"seat.heat.fl","value":2}]}]}"""
        assertEquals(0L, (RuleStore.decode(old).single().actions.single() as Action.Feature).durationMs)
        val v1 = """{"schemaVersion":1,"rules":[{"id":"o","triggers":[{"type":"event","kind":"ACC_ON"}],
            "actions":[{"type":"feature","feature":"seat.heat.fl","value":2,"durationSec":1200}]}]}"""
        assertEquals(min20, (RuleStore.decode(v1).single().actions.single() as Action.Feature).durationMs)
    }

    private fun errs(a: Action) = RuleValidator.validate(
        Rule("v", "v", true, listOf(Trigger.Event(SystemEvent.ACC_ON)), emptyList(), listOf(a))
    )

    @Test
    fun validator_duration() {
        assertTrue(errs(Action.Feature("seat.heat.fl", 2.0, min20)).isEmpty())
        assertTrue(errs(Action.Feature("seat.heat.fl", 2.0, -1)).single().contains("длительность"))
        assertTrue(errs(Action.Feature("seat.heat.fl", 2.0, RuleValidator.MAX_DURATION_MS + 1)).single().contains("длительность"))
        assertTrue(errs(Action.Feature("climate.temp", 22.0, min10)).single().contains("нельзя включить на время"))
        assertTrue(errs(Action.Feature("seat.heat.fl", 0.0, min10)).single().contains("нельзя включить на время"))
    }

    @Test
    fun schedule_dueAfterDuration() {
        val r = FeatureReverts()
        val p = r.onExecuted("rule", Action.Feature("seat.heat.fl", 2.0, min10), ok = true, nowMs = 1_000L)
        assertNotNull(p)
        assertEquals(1_000L + min10, p!!.dueAtMs)
        assertTrue(r.takeDue(min10).isEmpty())
        val due = r.takeDue(1_000L + min10)
        assertEquals(listOf(Action.Feature("seat.heat.fl", 0.0)), due.map { it.action })
        assertTrue(r.pending().isEmpty())
        assertTrue(r.takeDue(Long.MAX_VALUE / 2).isEmpty())
    }

    @Test
    fun rerun_replacesTimer_oldOneDoesNotFire() {
        val r = FeatureReverts()
        r.onExecuted("a", Action.Feature("seat.heat.fl", 2.0, min10), true, 0L)
        r.onExecuted("b", Action.Feature("seat.heat.fl", 3.0, min20), true, 5 * 60_000L)
        assertTrue(r.takeDue(min10).isEmpty())
        val due = r.takeDue(5 * 60_000L + min20)
        assertEquals(1, due.size)
        assertEquals("b", due.single().ruleId)
        assertEquals(3.0, due.single().value, 0.0)
    }

    @Test
    fun permanentWriteCancelsTimer_failedWriteKeepsIt() {
        val r = FeatureReverts()
        r.onExecuted("a", Action.Feature("seat.heat.fl", 2.0, min10), true, 0L)
        // Неудачная запись состояние не меняла — таймер остаётся.
        r.onExecuted("b", Action.Feature("seat.heat.fl", 3.0), false, 1L)
        assertEquals(1, r.pending().size)
        // Другая функция — отдельный таймер, этот не трогается.
        r.onExecuted("c", Action.Feature("seat.vent.fl", 1.0, min20), true, 2L)
        assertEquals(2, r.pending().size)
        // Бессрочная запись той же функции: старый возврат не должен сбросить новое значение.
        r.onExecuted("d", Action.Feature("seat.heat.fl", 3.0), true, 3L)
        assertEquals(listOf("seat.vent.fl"), r.pending().map { it.feature })
        // Не функция — ничего.
        assertNull(r.onExecuted("e", Action.Notify("x"), true, 4L))
    }

    @Test
    fun retry_limited_andSkippedIfRewritten() {
        val r = FeatureReverts()
        r.onExecuted("a", Action.Feature("seat.heat.fl", 2.0, min10), true, 0L)
        var p = r.takeDue(min10).single()
        repeat(FeatureReverts.MAX_ATTEMPTS - 1) {
            assertTrue(r.retry(p, min10))
            p = r.takeDue(min10 + FeatureReverts.RETRY_MS * 10).single()
        }
        assertFalse(r.retry(p, min10))
        // Функцию записали заново — повтор старого возврата не нужен.
        r.onExecuted("b", Action.Feature("seat.heat.fl", 1.0, min20), true, min10)
        assertFalse(r.retry(p.copy(attempts = 0), min10))
        assertEquals("b", r.pending().single().ruleId)
    }

    @Test
    fun clockMovedBack_revertsImmediately() {
        val r = FeatureReverts()
        r.onExecuted("a", Action.Feature("seat.heat.fl", 2.0, min20), true, 10_000_000L)
        assertTrue(r.takeDue(10_000_000L - FeatureReverts.CLOCK_SLACK_MS + 1).isEmpty())
        assertEquals(1, r.takeDue(10_000_000L - FeatureReverts.CLOCK_SLACK_MS - 1).size)
    }

    @Test
    fun encodeRestore_survivesRestart() {
        val r = FeatureReverts()
        r.onExecuted("a", Action.Feature("seat.heat.fl", 2.0, min10), true, 1_766_000_000_000L)
        r.onExecuted("b", Action.Feature(ScenarioFeatures.DEFROST, 1.0, min20), true, 1_766_000_000_500L)
        val copy = FeatureReverts()
        copy.restore(r.encode())
        assertEquals(r.pending(), copy.pending())
        // Битые и неизвестные элементы пропускаются.
        copy.restore("""{"v":1,"pending":[{"feature":"warp","value":1,"revertTo":0,"scheduledAt":1,"dueAt":2},7]}""")
        assertTrue(copy.pending().isEmpty())
    }

    @Test
    fun revertingSink_schedulesFromEngine_withoutBlocking() {
        val reverts = FeatureReverts()
        var now = 50_000L
        val sink = RevertingActionSink(ActionSink.DRY_RUN, reverts) { now }
        val eng = ScenarioEngine(sink)
        val rule = Rule(
            "heat", "Подогрев утром", true,
            listOf(Trigger.Event(SystemEvent.TIME, "07:30")), emptyList(),
            listOf(Action.Feature("seat.heat.fl", 2.0, min10))
        )
        assertTrue(eng.setRules(listOf(rule)).isEmpty())
        val done = eng.tick(1_000L, emptyMap(), listOf(EngineEvent(SystemEvent.TIME, "07:30")), LocalTime.of(7, 30))
        assertEquals(1, done.size)
        assertEquals(50_000L + min10, reverts.pending().single().dueAtMs)
        now += min10
        assertEquals(Action.Feature("seat.heat.fl", 0.0), reverts.takeDue(now).single().action)
    }

    @Test
    fun revertingSink_detailMentionsReturn() {
        val sink = RevertingActionSink(ActionSink.DRY_RUN, FeatureReverts()) { 0L }
        assertTrue(sink.execute("r", Action.Feature("seat.heat.fl", 2.0, min20)))
        assertEquals("через 20 мин — выкл", sink.lastDetail())
        assertTrue(sink.execute("r", Action.Notify("x")))
        assertNull(sink.lastDetail())
    }

    @Test
    fun labels_duration() {
        assertEquals("бессрочно", ScenarioLabels.durationText(0))
        assertEquals("на 10 мин", ScenarioLabels.durationText(min10))
        assertEquals(
            "Подогрев: водитель: 2, на 20 мин, затем выкл",
            ScenarioLabels.featureActionText(Action.Feature("seat.heat.fl", 2.0, min20))
        )
        assertEquals("Подогрев: водитель: 2", ScenarioLabels.featureActionText(Action.Feature("seat.heat.fl", 2.0)))
        assertEquals("Feature(seat.heat.fl=2.0, 600s)", Action.Feature("seat.heat.fl", 2.0, min10).describe())
    }
}
