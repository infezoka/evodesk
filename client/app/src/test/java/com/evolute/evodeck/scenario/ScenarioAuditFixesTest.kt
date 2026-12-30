package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalTime

/** Аудит сценариев 21.12.2026 (docs/SCENARIOS.md «Аудит 21.12»). */
class ScenarioAuditFixesTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val pack: ScenarioPresetPack by lazy {
        ScenarioPresets.parse(moduleFile("src/main/assets/scenario-presets.json").readText())
    }

    private fun notifyRule(id: String, trigger: Trigger) =
        Rule(id, id, true, listOf(trigger), emptyList(), listOf(Action.Notify(id)), 0L, 0)

    // --- триггеры: написание сигнала ---

    /** Триггер с propId в верхнем регистре: раньше прямой lookup не находил значение. */
    @Test
    fun changeTrigger_upperCasePropIdFires() {
        val e = ScenarioEngine()
        e.setRules(listOf(notifyRule("lock", Trigger.Change("0x2140045A", 2.0))))
        e.tick(0, mapOf("0x2140045a" to 1.0), time = LocalTime.NOON)
        assertEquals(listOf("lock: Notify(lock)"), e.tick(1_000, mapOf("0x2140045a" to 2.0), time = LocalTime.NOON))
    }

    /** Триггер коротким ключом, а в карте только propId (сухой прогон/старые снимки). */
    @Test
    fun thresholdTrigger_shortKeyReadsPropId() {
        val e = ScenarioEngine()
        e.setRules(listOf(notifyRule("hot", Trigger.Threshold("batteryTemp", CmpOp.GT, 26.0))))
        e.tick(0, mapOf("0x216004b0" to 20.0), time = LocalTime.NOON)
        assertEquals(1, e.tick(1_000, mapOf("0x216004b0" to 27.0), time = LocalTime.NOON).size)
    }

    // --- CycleDetector: ключ и propId — один сигнал ---

    @Test
    fun cycle_keyAndPropIdAreSameSignal() {
        val a = Rule("A", "A", true, listOf(Trigger.Change("flSeatHeat", 1.0)), emptyList(),
            listOf(Action.SetSignal("0x21400245", 1.0)), 0L, 0)
        val b = Rule("B", "B", true, listOf(Trigger.Change("flSeatVent", 1.0)), emptyList(),
            listOf(Action.SetSignal("0x21400244", 1.0)), 0L, 0)
        assertEquals(listOf("A", "B"), CycleDetector.findCycles(listOf(a, b)))
    }

    @Test
    fun cycle_presetsHaveNoCycles() {
        assertTrue(CycleDetector.findCycles(pack.rules).isEmpty())
    }

    // --- отложенные BOOT_READY / ACC_ON ---

    @Test
    fun pendingEvent_waitsForDataThenTimesOut() {
        val p = PendingEvent(maxWaitMs = 30_000)
        assertFalse("не взведено", p.take(0, haveData = true))
        p.arm(1_000)
        p.arm(5_000) // повтор не сдвигает отсчёт
        assertFalse("нет данных — ждём", p.take(2_000, haveData = false))
        assertTrue("данные пришли", p.take(3_000, haveData = true))
        assertFalse("выдано один раз", p.take(3_500, haveData = true))
        p.arm(10_000)
        assertFalse(p.take(39_999, haveData = false))
        assertTrue("таймаут без данных", p.take(40_000, haveData = false))
        p.arm(50_000)
        p.clear()
        assertFalse(p.pending)
    }

    /** BOOT_READY с условием по сигналу срабатывает, если событие подано вместе с данными. */
    @Test
    fun bootEvent_withDataSatisfiesSignalCondition() {
        val r = Rule("boot", "boot", true, listOf(Trigger.Event(SystemEvent.BOOT_READY)),
            listOf(Condition.Signal("0x216004b0", CmpOp.LT, 10.0)), listOf(Action.Notify("холодно")), 0L, 0)
        val empty = ScenarioEngine().also { it.setRules(listOf(r)) }
        assertTrue("пустая карта — условие ложно (старое поведение)",
            empty.tick(0, emptyMap(), listOf(EngineEvent(SystemEvent.BOOT_READY))).isEmpty())
        val fresh = ScenarioEngine().also { it.setRules(listOf(r)) }
        assertEquals(1, fresh.tick(0, mapOf("0x216004b0" to 5.0), listOf(EngineEvent(SystemEvent.BOOT_READY))).size)
    }

    // --- статус правил ---

    @Test
    fun ruleActivity_recordsSuccessAndFailureIgnoresCooldown() {
        val a = RuleActivity()
        a.record(listOf("r1: Notify(x)"), listOf("r2: COOLDOWN"), 100)
        assertTrue(a.get("r1")!!.ok)
        assertNull("COOLDOWN не затирает статус", a.get("r2"))
        a.record(listOf("r1: Feature(a=1.0)"), listOf("r1: Feature(b=1.0) не выполнено"), 200)
        val e = a.get("r1")!!
        assertFalse(e.ok)
        assertEquals(200L, e.atMs)
        assertEquals(listOf("Feature(a=1.0)", "Feature(b=1.0) не выполнено"), e.lines)
        a.record(emptyList(), listOf("r3: лимит 6/ч"), 300)
        assertFalse(a.get("r3")!!.ok)
        a.clear()
        assertTrue(a.snapshot().isEmpty())
    }

    // --- подтверждение владельца климата ---

    @Test
    fun ownerBlocked_coversFifoFeaturesOnly() {
        val seat = pack.byId("preset.seat.heat.driver")!!.rule
        assertEquals(
            listOf("seat.heat.fl", "seat.vent.fl", "wheel.heat"),
            ScenarioSafety.ownerBlocked(seat, false).map { it.id }
        )
        assertTrue(ScenarioSafety.ownerBlocked(seat, true).isEmpty())
        assertTrue("уведомление не требует климата",
            ScenarioSafety.ownerBlocked(pack.byId("preset.battery.low")!!.rule, false).isEmpty())
    }

    // --- пресеты ---

    /** «Сброс» по TIME каждые 5 минут выключал вручную включённый подогрев. */
    @Test
    fun seatOff_firesOnlyOnEnteringBand() {
        val off = pack.byId("preset.seat.off.driver")!!.rule
        assertTrue(off.triggers.none { it is Trigger.Event })
        val e = ScenarioEngine().also { it.setRules(listOf(off.copy(enabled = true))) }
        e.tick(0, mapOf("0x216004b0" to 20.0), listOf(EngineEvent(SystemEvent.TIME, "12:00")), LocalTime.NOON)
        assertTrue("в полосе с самого начала — не трогаем",
            e.tick(1_000, mapOf("0x216004b0" to 20.0), listOf(EngineEvent(SystemEvent.TIME, "12:01")), LocalTime.NOON).isEmpty())
        e.tick(2_000, mapOf("0x216004b0" to 17.0), time = LocalTime.NOON)
        assertEquals("вошли в полосу снизу: сиденья и руль выключены", 3, e.tick(3_000, mapOf("0x216004b0" to 19.0), time = LocalTime.NOON).size)
    }

    @Test
    fun presetConflicts_symmetricOnlyWhenBothEnabled() {
        val heat = pack.byId("preset.seat.heat.driver")!!.rule
        val cold = pack.byId("preset.cold.heatseats")!!.rule
        assertTrue(ScenarioPresets.conflicts(listOf(heat.copy(enabled = true), cold), pack).isEmpty())
        val c = ScenarioPresets.conflicts(listOf(heat.copy(enabled = true), cold.copy(enabled = true)), pack)
        assertEquals(listOf("preset.cold.heatseats"), c["preset.seat.heat.driver"])
        assertEquals(listOf("preset.seat.heat.driver"), c["preset.cold.heatseats"])
        val vent = pack.byId("preset.seat.vent.driver")!!.rule.copy(enabled = true)
        val hot = pack.byId("preset.hot.ventseats")!!.rule.copy(enabled = true)
        assertEquals(listOf("preset.seat.vent.driver"), ScenarioPresets.conflicts(listOf(vent, hot), pack)["preset.hot.ventseats"])
    }

    @Test
    fun presetParse_rejectsUnknownConflict() {
        val bad = """{"schemaVersion":2,"presets":[{"id":"a","description":"d","conflicts":["nope"]}],
            "rules":[{"id":"a","triggers":[{"type":"event","kind":"TIME"}],
            "actions":[{"type":"notify","text":"x"}]}]}"""
        try {
            ScenarioPresets.parse(bad)
            throw AssertionError("ожидалась ошибка")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("nope"))
        }
    }

    // --- сохранение ---

    @Test
    fun upsert_keepsPositionAndCollapsesDuplicates() {
        val a = notifyRule("a", Trigger.Event(SystemEvent.TIME))
        val b = notifyRule("b", Trigger.Event(SystemEvent.TIME))
        val c = notifyRule("c", Trigger.Event(SystemEvent.TIME))
        val b2 = b.copy(name = "B2")
        assertEquals(listOf(a, b2, c), upsertRule(listOf(a, b, c), b2))
        assertEquals(listOf(a, b, c), upsertRule(listOf(a, b), c))
        assertEquals(listOf(a, b2), upsertRule(listOf(a, b, b), b2))
    }

    /** Старый файл с удалёнными пассажирскими пресетами (масса сиденья) читается как есть. */
    @Test
    fun legacyPassengerPresetStillLoads() {
        val json = """{"schemaVersion":2,"rules":[{"id":"preset.seat.heat.pass","name":"x","enabled":true,
            "triggers":[{"type":"event","kind":"TIME"}],
            "conditions":[{"type":"signal","id":"0x21400249","op":"GT","value":0.5}],
            "actions":[{"type":"feature","feature":"seat.heat.fr","value":2}],"cooldownSec":600}]}"""
        val d = RuleStore.decodeLenient(json)
        assertTrue(d.errors.isEmpty())
        assertTrue(RuleValidator.validate(d.rules.single()).isEmpty())
    }
}
