package com.evolute.evodeck.scenario

import com.evolute.evodeck.scenario.FeatureReverts.Drop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalTime

/** «Выключить, когда…»: подогрев, включённый по холоду, гарантированно выключается при 26 °C. */
class FeatureUntilTest {

    private val cabin = ScenarioFeatures.CABIN_TEMP_ID
    private val at26 = Condition.Signal(cabin, CmpOp.GE, 26.0)
    private val heat = Action.Feature("seat.heat.fl", 2.0, until = at26)
    private val sec = 1_000L

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).first { it.exists() }

    private val pack: ScenarioPresetPack by lazy {
        ScenarioPresets.parse(moduleFile("src/main/assets/scenario-presets.json").readText())
    }

    /** Копия с машины 25.12.2026: пресет, в котором пользователь поставил руль на 1. */
    private val fromCar = """{"schemaVersion":2,"rules":[
        {"id":"preset.lock.close","name":"Закрыл машину — люк и шторка","enabled":true,"triggers":[{"type":"change","signal":"0x2140045a","to":2}],"conditions":[{"type":"signal","id":"0x214028c2","op":"LE","value":5}],"actions":[{"type":"feature","feature":"sunroof.close_if_open","value":0},{"type":"feature","feature":"sunshade.close","value":0}],"cooldownSec":120,"maxPerHour":6,"hysteresis":0},
        {"id":"preset.unlock.parked","name":"Отпереть двери на парковке (только если заперта)","enabled":true,"triggers":[{"type":"change","signal":"0x21400149","to":15},{"type":"threshold","signal":"speed","op":"LE","value":1,"hysteresis":0,"debounceMs":1000}],"conditions":[{"type":"all","items":[{"type":"gearP","parkValue":15},{"type":"cmp","signal":"speed","op":"LE","value":1},{"type":"signal","id":"0x2140045a","op":"EQ","value":2}]}],"actions":[{"type":"feature","feature":"doors.unlock","value":1}],"cooldownSec":30,"maxPerHour":10,"hysteresis":0},
        {"id":"preset.seat.heat.driver","name":"Подогрев водителя по холоду","enabled":true,"triggers":[{"type":"event","kind":"TIME"},{"type":"threshold","signal":"0x216004b0","op":"LT","value":18,"hysteresis":0.5,"debounceMs":0}],"conditions":[{"type":"all","items":[{"type":"signal","id":"0x216004b0","op":"LT","value":18}]}],"actions":[{"type":"feature","feature":"seat.heat.fl","value":2},{"type":"feature","feature":"seat.vent.fl","value":0},{"type":"feature","feature":"wheel.heat","value":1}],"cooldownSec":600,"maxPerHour":6,"hysteresis":0.5}]}"""

    /**
     * Машина и рантайм в миниатюре: порядок тика — как в ScenarioRuntime.tickOnce.
     * [accept] = false — запись закрыта (WriteGate, 260717) или демон не отвечает.
     */
    private class Car(rules: List<Rule>, var accept: Boolean = true) {
        val status = hashMapOf("0x21400244" to 0.0, "0x21400245" to 0.0, "0x21400423" to 4.0)
        val sent = ArrayList<String>()
        val reverts = FeatureReverts()
        var temp = 5.0
        var now = 0L
        private val inner = object : ActionSink {
            override fun execute(ruleId: String, action: Action): Boolean {
                val f = action as Action.Feature
                if (!accept) return false
                sent += "${f.feature}=${f.value.toInt()}"
                when (f.feature) {
                    "seat.heat.fl" -> status["0x21400244"] = f.value
                    "seat.vent.fl" -> status["0x21400245"] = f.value
                    "wheel.heat" -> status["0x21400423"] = f.value
                }
                return true
            }
        }
        private val eng = ScenarioEngine(RevertingActionSink(inner, reverts) { now })

        init {
            assertTrue(eng.setRules(rules).toString(), eng.setRules(rules).isEmpty())
        }

        fun run(seconds: Int, data: Boolean = true) = repeat(seconds) {
            now += 1_000L
            val values = if (data) status + ("0x216004b0" to temp) else emptyMap()
            val r = reverts.takeUntil(values, now)
            r.release.forEach { p -> reverts.released(p, inner.execute("until", p.action), now) }
            val minute = now / 60_000L
            val ev = if (now % 60_000L == 0L) listOf(EngineEvent(SystemEvent.TIME, "10:%02d".format(minute % 60))) else emptyList()
            eng.tick(now, values, ev, LocalTime.NOON)
        }

        fun count(cmd: String) = sent.count { it == cmd }
    }

    private fun heatRule() = ScenarioPresets.addUntil(RuleStore.decode(fromCar), pack).rules

    @Test
    fun coldTurnsOn_at26TurnsOff_andDoesNotTurnOnAgain() {
        val car = Car(heatRule())
        car.temp = 15.0
        car.run(120)
        assertEquals(1, car.count("seat.heat.fl=2"))
        assertEquals(1, car.count("wheel.heat=1"))
        // Между 18 и 26 — работает, как включили.
        car.temp = 22.0
        car.run(1_800)
        assertEquals(0, car.count("seat.heat.fl=0"))
        car.temp = 25.5
        car.run(600)
        assertEquals("25,5 °C — ещё рано", 0, car.count("seat.heat.fl=0"))
        car.temp = 26.0
        car.run(15)
        assertEquals(1, car.count("seat.heat.fl=0"))
        assertEquals("руль: выкл — 4", 1, car.count("wheel.heat=4"))
        assertTrue("подтверждено статусом, ожиданий нет", car.reverts.pending().isEmpty())
        // Дальше сидим при 26 и при 20 — снова не включается и «выкл» не повторяется.
        car.run(3_600)
        car.temp = 20.0
        car.run(3_600)
        assertEquals(1, car.count("seat.heat.fl=2"))
        assertEquals(1, car.count("seat.heat.fl=0"))
        assertEquals(1, car.count("wheel.heat=4"))
        // Опять холодно — новый цикл.
        car.temp = 10.0
        car.run(120)
        assertEquals(2, car.count("seat.heat.fl=2"))
    }

    @Test
    fun singleSpikeOrLostDataDoNotTurnOff() {
        val car = Car(heatRule())
        car.temp = 15.0
        car.run(120)
        repeat(20) {
            car.temp = 27.0
            car.run(5)
            car.temp = 22.0
            car.run(5)
        }
        car.temp = 27.0
        repeat(10) {
            car.run(8)
            car.run(3, data = false)
        }
        assertEquals(0, car.count("seat.heat.fl=0"))
        car.run(12)
        assertEquals(1, car.count("seat.heat.fl=0"))
    }

    /** Выключили сами → сценарий не вмешивается; включили сами после этого — тоже. */
    @Test
    fun manualOffReleasesHold_manualOnAfterwardsIsKept() {
        val car = Car(heatRule())
        car.temp = 15.0
        car.run(70)
        car.temp = 20.0
        car.run(60)
        car.status["0x21400244"] = 0.0
        car.run(15)
        assertEquals(listOf("wheel.heat"), car.reverts.pending().map { it.feature })
        car.status["0x21400244"] = 3.0
        car.temp = 27.0
        car.run(60)
        assertEquals("ручное включение не трогаем", 0, car.count("seat.heat.fl=0"))
        assertEquals("руль включал сценарий — выключает", 1, car.count("wheel.heat=4"))
    }

    /** Запись закрыта (260717) — не включилось, значит и выключать нечего: ни одной команды. */
    @Test
    fun closedWriteGate_noHoldNoWrites() {
        val car = Car(heatRule(), accept = false)
        car.temp = 15.0
        car.run(1_300)
        assertTrue(car.reverts.pending().isEmpty())
        car.temp = 27.0
        car.run(120)
        assertTrue(car.sent.isEmpty())
    }

    /** Команда «выкл» не прошла — повторяем раз в минуту, потом реже, но не бросаем. */
    @Test
    fun failedOffIsRetriedUntilItWorks() {
        val car = Car(heatRule())
        car.temp = 15.0
        car.run(70)
        car.temp = 27.0
        car.accept = false
        car.run(40)
        assertEquals(1, car.reverts.pending().first { it.feature == "seat.heat.fl" }.attempts)
        car.run(3_600)
        val n = car.reverts.pending().first { it.feature == "seat.heat.fl" }.attempts
        assertTrue("за час попыток $n", n in 10..20)
        car.accept = true
        car.run(660)
        assertEquals(1, car.count("seat.heat.fl=0"))
        assertTrue(car.reverts.pending().isEmpty())
    }

    /** Команда принята, но статус не изменился — ещё две попытки и строка в журнал. */
    @Test
    fun unconfirmedOffIsSentThreeTimes() {
        val r = FeatureReverts()
        r.onExecuted("a", heat, ok = true, nowMs = 0L)
        val on = mapOf(cabin to 27.0, "0x21400244" to 2.0)
        var sent = 0
        var drop: Drop? = null
        for (t in 1..200) {
            val x = r.takeUntil(on, t * sec)
            x.release.forEach { sent++; r.released(it, true, t * sec) }
            x.dropped.forEach { drop = it.second }
        }
        assertEquals(FeatureReverts.MAX_SENT, sent)
        assertEquals(Drop.UNCONFIRMED, drop)
        assertTrue(r.pending().isEmpty())
    }

    /** «Проверить» в тёплом салоне: минуту видно, что включилось, потом выключается. */
    @Test
    fun manualRunIsVisibleForAMinute() {
        val r = FeatureReverts()
        r.onExecuted("a", heat, ok = true, nowMs = 0L, manual = true)
        val on = mapOf(cabin to 26.0, "0x21400244" to 2.0)
        val first = (1..200).first { t -> r.takeUntil(on, t * sec).release.isNotEmpty() }
        assertTrue("на $first-й секунде", first in 61..75)
    }

    @Test
    fun newWriteReplacesHold_andForeignReleaseIsIgnored() {
        val r = FeatureReverts()
        val old = r.onExecuted("a", heat, true, 0L)!!
        r.onExecuted("b", heat.copy(value = 3.0), true, 1L)
        r.released(old, true, 5L)
        assertEquals(3.0, r.pending().single().value, 0.0)
        assertEquals(0, r.pending().single().sent)
        // Бессрочное значение другого правила — ожидания нет.
        r.onExecuted("c", Action.Feature("seat.heat.fl", 1.0), true, 2L)
        assertFalse(r.hasUntil())
    }

    /** Часы ГУ прыгают при загрузке: ожидание без срока из-за этого не срабатывает. */
    @Test
    fun clockJumpDoesNotFireHoldWithoutDeadline() {
        val r = FeatureReverts()
        r.onExecuted("a", heat, true, 1_798_147_188_656L)
        assertTrue(r.takeDue(10_800_000L).isEmpty())
        assertTrue(r.takeDue(Long.MAX_VALUE - 1).isEmpty())
        assertEquals(1, r.pending().size)
        // Со сроком — как раньше: что раньше наступит.
        r.onExecuted("a", heat.copy(durationMs = 600_000L), true, 0L)
        assertEquals(1, r.takeDue(600_000L).size)
    }

    @Test
    fun holdSurvivesRestart() {
        val r = FeatureReverts()
        r.onExecuted("a", heat, true, 1L)
        r.onExecuted("a", Action.Feature("wheel.heat", 1.0, 600_000L, at26), true, 2L)
        val copy = FeatureReverts()
        copy.restore(r.encode())
        assertEquals(r.pending(), copy.pending())
        assertTrue(copy.hasUntil())
        val x = (1..60).flatMap { t ->
            copy.takeUntil(mapOf(cabin to 26.5, "0x21400244" to 2.0, "0x21400423" to 1.0), t * sec).release
                .onEach { copy.released(it, true, t * sec) }
        }
        assertTrue(x.map { it.action }.containsAll(listOf(Action.Feature("seat.heat.fl", 0.0), Action.Feature("wheel.heat", 4.0))))
        // Ни срока, ни понятного условия — элемент пропускается.
        copy.restore("""{"v":1,"pending":[{"feature":"seat.heat.fl","value":2,"revertTo":0,"scheduledAt":1,"until":{"type":"?"}}]}""")
        assertTrue(copy.pending().isEmpty())
    }

    @Test
    fun statusTellsOff() {
        assertEquals(true, ScenarioFeatures.isOff("seat.heat.fl", mapOf("0x21400244" to 0.0)))
        assertEquals(false, ScenarioFeatures.isOff("seat.vent.rr", mapOf("0x2140024f" to 1.0)))
        assertEquals(true, ScenarioFeatures.isOff("wheel.heat", mapOf("0x21400423" to 4.0)))
        assertEquals(false, ScenarioFeatures.isOff("wheel.heat", mapOf("0x21400423" to 1.0)))
        assertNull(ScenarioFeatures.isOff("seat.heat.fl", emptyMap()))
        assertNull(ScenarioFeatures.isOff("climate.ac", mapOf("0x214004bc" to 0.0)))
    }

    // ------------------------------------------------------------------ правило, JSON, пресеты

    @Test
    fun json_roundTrip_oldFilesHaveNoUntil() {
        val rule = pack.byId("preset.seat.heat.driver")!!.rule
        assertEquals(listOf(rule), RuleStore.decode(RuleStore.encode(listOf(rule))))
        assertTrue(RuleStore.decode(fromCar).flatMap { it.actions }.filterIsInstance<Action.Feature>().all { it.until == null })
        assertFalse(RuleStore.encode(RuleStore.decode(fromCar)).contains("until"))
    }

    private fun errs(a: Action, cond: List<Condition> = emptyList()) =
        RuleValidator.validate(Rule("v", "v", true, listOf(Trigger.Event(SystemEvent.TIME)), cond, listOf(a)))

    @Test
    fun validator() {
        val cold = listOf<Condition>(Condition.Signal(cabin, CmpOp.LT, 18.0))
        assertTrue(errs(heat, cold).isEmpty())
        assertTrue(errs(heat.copy(value = 0.0)).single().contains("нельзя выключить по условию"))
        assertTrue(errs(Action.Feature("climate.temp", 22.0, until = at26)).single().contains("нельзя выключить по условию"))
        assertTrue(errs(heat.copy(until = Condition.Signal("нет", CmpOp.GE, 1.0))).single().contains("неизвестный сигнал"))
        // Выключить при 16, а включать при < 18 — бегало бы по кругу.
        assertTrue(errs(heat.copy(until = Condition.Signal(cabin, CmpOp.GE, 16.0)), cold).single().contains("разведите"))
        assertTrue(errs(heat.copy(until = Condition.Signal("batteryTemp", CmpOp.GE, 16.0)), cold).single().contains("разведите"))
    }

    /** В паке не осталось «включил и забыл» для подогрева, вентиляции и руля. */
    @Test
    fun pack_everyHeatAndVentHasWayOff() {
        val on = pack.presets.flatMap { p -> p.rule.actions.filterIsInstance<Action.Feature>().map { p.rule.id to it } }
            .filter { (_, a) -> a.feature.startsWith("seat.") || a.feature == "wheel.heat" }
            .filter { (_, a) -> ScenarioFeatures.revertValue(ScenarioFeatures.byId(a.feature)!!, a.value) != null }
        assertEquals(11, on.size)
        on.forEach { (id, a) -> assertTrue("$id ${a.feature}", a.until != null) }
        assertTrue(on.filter { (_, a) -> "heat" in a.feature }.all { (_, a) -> a.until == at26 })
    }

    @Test
    fun carCopy_getsOnlyUntil_lockAndUnlockUntouched() {
        val before = RuleStore.decode(fromCar)
        assertTrue("обычная миграция правленую копию не трогает", ScenarioPresets.migrate(before, pack).updated.isEmpty())
        val m = ScenarioPresets.addUntil(before, pack)
        assertEquals(listOf("preset.seat.heat.driver"), m.updated)
        assertEquals(before.take(2), m.rules.take(2))
        val a = m.rules[2]
        assertEquals(
            listOf(heat, Action.Feature("seat.vent.fl", 0.0), Action.Feature("wheel.heat", 1.0, until = at26)), a.actions
        )
        assertEquals("остальное — как было", before[2], a.copy(actions = before[2].actions))
        assertTrue(ScenarioPresets.addUntil(m.rules, pack).updated.isEmpty())
    }

    @Test
    fun addUntil_respectsOwnConditionsAndDurations() {
        val r = RuleStore.decode(fromCar)[2]
        val warmer = r.copy(conditions = listOf(Condition.Signal(cabin, CmpOp.LT, 30.0)))
        assertTrue("свои условия — не трогаем", ScenarioPresets.addUntil(listOf(warmer), pack).updated.isEmpty())
        val timed = r.copy(actions = listOf(Action.Feature("seat.heat.fl", 2.0, 600_000L)))
        assertTrue("своя длительность — не трогаем", ScenarioPresets.addUntil(listOf(timed), pack).updated.isEmpty())
    }

    /** Нетронутые копии прошлой версии пака обновляются целиком. */
    @Test
    fun untouchedPreviousPresets_areMigrated() {
        listOf("preset.seat.heat.driver", "preset.cold.heatseats", "preset.morning.prewarm", "preset.seat.vent.driver", "preset.hot.ventseats").forEach { id ->
            val prev = pack.legacy[id].orEmpty().last()
            assertTrue(id, prev.actions.filterIsInstance<Action.Feature>().all { it.until == null })
            val m = ScenarioPresets.migrate(listOf(prev.copy(enabled = true)), pack)
            assertEquals(pack.byId(id)!!.rule.copy(enabled = true), m.rules.single())
        }
    }

    @Test
    fun labelsAndSinkDetail() {
        assertEquals("Подогрев: водитель: 2; выкл, когда Температура в салоне >= 26 °C", ScenarioLabels.featureActionText(heat))
        val sink = RevertingActionSink(ActionSink.DRY_RUN, FeatureReverts()) { 0L }
        assertTrue(sink.execute("r", heat))
        assertEquals("выкл, когда Температура в салоне >= 26 °C", sink.lastDetail())
        assertEquals("Feature(seat.heat.fl=2.0, until $cabin)", heat.describe())
    }
}
