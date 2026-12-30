package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

/** Дерево условий, гистерезис, время суток, GearP, анти-самозапуск и JSON. */
class ScenarioConditionsTest {

    private fun v(vararg kv: Pair<String, Number>): Map<String, Double> =
        kv.associate { it.first to it.second.toDouble() }

    private fun ev(kind: SystemEvent, arg: String? = null) = listOf(EngineEvent(kind, arg))

    private val noon: LocalTime = LocalTime.of(12, 0)

    private fun eval(
        c: Condition,
        values: Map<String, Double>,
        h: Double = 0.0,
        at: LocalTime = noon
    ) = ConditionEvaluator(h).eval(c, values, at)

    // --- дерево ---

    @Test
    fun tree_allAnyNotAndNesting() {
        val speed = v("speed" to 50, "gear" to 14)
        val stopped = v("speed" to 0, "0x21400149" to 15)

        assertTrue(eval(Condition.All(emptyList()), speed))
        assertFalse(eval(Condition.Any(emptyList()), speed))

        val fast = Condition.Compare("speed", CmpOp.GT, 30.0)
        val drive = Condition.Compare("gear", CmpOp.EQ, 14.0)
        val park = Condition.GearP()

        assertTrue(eval(Condition.All(listOf(fast, drive)), speed))
        assertFalse(eval(Condition.All(listOf(fast, park)), speed))
        assertTrue(eval(Condition.Any(listOf(park, fast)), speed))
        assertTrue(eval(Condition.Not(park), speed))
        assertFalse(eval(Condition.Not(park), stopped))

        // Вложенность: НЕ (быстро И (P ИЛИ передача D))
        val nested = Condition.Not(
            Condition.All(
                listOf(
                    fast,
                    Condition.Any(listOf(park, drive))
                )
            )
        )
        assertFalse(eval(nested, speed))
        assertTrue(eval(nested, v("speed" to 0, "gear" to 0)))
    }

    // --- сравнения по propId и отсутствие сигнала ---

    @Test
    fun signal_byPropIdAndMissingIsFalse() {
        val mass = Condition.Signal("0x21400248", CmpOp.GT, 0.5)
        assertTrue(eval(mass, v("0x21400248" to 1)))
        assertFalse(eval(mass, v("0x21400248" to 0)))
        assertFalse("нет сигнала — ложь", eval(mass, v("speed" to 50)))
        assertFalse("NaN — ложь", eval(mass, mapOf("0x21400248" to Double.NaN)))

        // Короткий ключ и propId взаимозаменяемы: lookup идёт по каталогу.
        assertTrue(eval(Condition.Signal("batteryTemp", CmpOp.LT, 18.0), v("0x216004b0" to 17.5)))
        assertTrue(eval(Condition.Compare("0x216004b0", CmpOp.LT, 18.0), v("batteryTemp" to 17.5)))

        val ops = listOf(
            CmpOp.GT to false, CmpOp.GE to true, CmpOp.EQ to true,
            CmpOp.NE to false, CmpOp.LT to false, CmpOp.LE to true
        )
        ops.forEach { (op, expected) ->
            assertEquals("$op", expected, eval(Condition.Signal("0x21400248", op, 1.0), v("0x21400248" to 1)))
        }
    }

    // --- время суток ---

    @Test
    fun timeRange_dayAndOvernight() {
        val morning = Condition.TimeRange("06:30", "08:00")
        assertTrue(morning.contains(LocalTime.of(6, 30)))
        assertTrue(morning.contains(LocalTime.of(7, 15)))
        assertTrue(morning.contains(LocalTime.of(8, 0)))
        assertFalse(morning.contains(LocalTime.of(8, 1)))
        assertFalse(morning.contains(LocalTime.of(6, 29)))

        val night = Condition.TimeRange("22:00", "06:00")
        assertTrue("через полночь", night.contains(LocalTime.of(23, 30)))
        assertTrue(night.contains(LocalTime.of(0, 15)))
        assertTrue(night.contains(LocalTime.of(6, 0)))
        assertFalse(night.contains(LocalTime.of(12, 0)))

        assertTrue("from == to — весь день", Condition.TimeRange("00:00", "00:00").contains(LocalTime.of(13, 0)))
        assertTrue(eval(morning, v(), at = LocalTime.of(7, 0)))
        assertFalse(eval(morning, v(), at = LocalTime.of(12, 0)))
    }

    // --- GearP ---

    @Test
    fun gearP_readsConfirmedSelector() {
        val p = Condition.GearP()
        assertTrue(eval(p, v("0x21400149" to 15)))
        assertTrue(eval(p, v("gearSel" to 15)))
        assertFalse(eval(p, v("0x21400149" to 14)))
        assertFalse(eval(p, v()))
    }

    // --- гистерезис ---

    @Test
    fun hysteresis_temperatureLatchesUntilBandExit() {
        val cold = Condition.Signal("0x216004b0", CmpOp.LT, 18.0)
        val e = ConditionEvaluator(0.5)

        assertFalse(e.eval(cold, v("0x216004b0" to 18.2)))
        assertTrue(e.eval(cold, v("0x216004b0" to 17.9)))
        assertTrue("в полосе держим", e.eval(cold, v("0x216004b0" to 18.4)))
        assertFalse("вышли из полосы", e.eval(cold, v("0x216004b0" to 18.6)))
        assertFalse(e.eval(cold, v("0x216004b0" to 18.1)))
        assertTrue(e.eval(cold, v("0x216004b0" to 17.7)))
    }

    @Test
    fun hysteresis_ignoredForNonTemperatureSignals() {
        // Масса сиденья: 1 → 0 должно сразу давать false, а не залипать на 1.
        val mass = Condition.Signal("0x21400248", CmpOp.GT, 0.5)
        val e = ConditionEvaluator(0.5)
        assertTrue(e.eval(mass, v("0x21400248" to 1)))
        assertFalse(e.eval(mass, v("0x21400248" to 0)))
    }

    @Test
    fun hysteresis_missingSignalResetsLatch() {
        val cold = Condition.Compare("batteryTemp", CmpOp.LT, 18.0)
        val e = ConditionEvaluator(0.5)
        assertTrue(e.eval(cold, v("batteryTemp" to 17.0)))
        assertTrue(e.eval(cold, v("batteryTemp" to 18.4)))
        assertFalse(e.eval(cold, v())) // данных нет — условие ложь и защёлка сброшена
        assertFalse("после разрыва снова обычное сравнение", e.eval(cold, v("batteryTemp" to 18.4)))
        assertTrue(e.eval(cold, v("batteryTemp" to 17.9)))
    }

    @Test
    fun engine_appliesRuleHysteresis() {
        val rule = Rule(
            "warm", "Тепло", true,
            listOf(Trigger.Event(SystemEvent.TIME)),
            listOf(Condition.Compare("batteryTemp", CmpOp.LT, 18.0)),
            listOf(Action.Notify("холодно")),
            cooldownMs = 0, maxPerHour = 0, hysteresis = 0.5
        )
        val e = ScenarioEngine()
        assertEquals(emptyMap<String, List<String>>(), e.setRules(listOf(rule)))
        fun tick(t: Long, temp: Double) =
            e.tick(t, v("batteryTemp" to temp), ev(SystemEvent.TIME, "09:00"))

        assertTrue(tick(0, 18.2).isEmpty())
        assertEquals(1, tick(1, 17.8).size)
        assertEquals("в полосе условие ещё истинно", 1, tick(2, 18.4).size)
        assertTrue("вышли из полосы", tick(3, 18.6).isEmpty())
    }

    // --- cooldown и анти-самозапуск ---

    @Test
    fun engine_cooldownBlocksRepeatAndLogs() {
        val rule = Rule(
            "cd", "cd", true, listOf(Trigger.Event(SystemEvent.TIME)), emptyList(),
            listOf(Action.Notify("x")), cooldownMs = 60_000, maxPerHour = 0
        )
        val e = ScenarioEngine()
        e.setRules(listOf(rule))
        assertEquals(1, e.tick(0, v(), ev(SystemEvent.TIME, "10:00")).size)
        assertTrue(e.tick(1_000, v(), ev(SystemEvent.TIME, "10:01")).isEmpty())
        assertTrue(e.lastSkipped.single().endsWith("COOLDOWN"))
        assertEquals(1, e.tick(60_000, v(), ev(SystemEvent.TIME, "10:02")).size)
    }

    @Test
    fun loopGuard_knowsWrittenSignals() {
        val windows = Rule(
            "w", "w", true, listOf(Trigger.Event(SystemEvent.READY)), emptyList(),
            listOf(Action.Feature("window.fl", 0.0), Action.Feature("climate.fan_up", 1.0)), 0L, 0
        )
        val writes = LoopGuard.writes(windows)
        assertTrue("окно FL — запись 0x21400289", "0x21400289" in writes)
        assertFalse("нажатие клавиши сигнал не меняет", "0x2140035c" in writes)
        assertTrue(LoopGuard.suppress(writes, Trigger.Change("0x21400289", 2.0)))
        assertFalse(LoopGuard.suppress(writes, Trigger.Change("0x2140028a", 2.0)))

        val temp = Rule(
            "t", "t", true, listOf(Trigger.Event(SystemEvent.READY)), emptyList(),
            listOf(Action.Feature("climate.temp", 22.0)), 0L, 0
        )
        val tw = LoopGuard.writes(temp)
        assertTrue("0x21600285" in tw)

        val set = Rule(
            "s", "s", true, listOf(Trigger.Event(SystemEvent.READY)), emptyList(),
            listOf(Action.SetSignal("batteryTemp", 20.0)), 0L, 0
        )
        val sw = LoopGuard.writes(set)
        assertTrue("короткое имя", "batteryTemp" in sw)
        assertTrue("propId того же сигнала", "0x216004b0" in sw)
    }

    // --- JSON ---

    @Test
    fun json_v2RoundtripNewConditions() {
        val rule = Rule(
            "complex", "Сложное", false,
            listOf(
                Trigger.Event(SystemEvent.TIME),
                Trigger.Change("0x2140045a", 2.0),
                Trigger.Threshold("0x216004b0", CmpOp.LT, 18.0, 0.5, 100L)
            ),
            listOf(
                Condition.All(
                    listOf(
                        Condition.Signal("0x21400248", CmpOp.GT, 0.5),
                        Condition.Any(
                            listOf(
                                Condition.TimeRange("22:00", "06:00"),
                                Condition.Not(Condition.GearP())
                            )
                        )
                    )
                )
            ),
            listOf(Action.Feature("seat.heat.fl", 2.0), Action.Notify("ok")),
            cooldownMs = 1234L, maxPerHour = 7, hysteresis = 0.5
        )
        val json = RuleStore.encode(listOf(rule))
        assertTrue(json.startsWith("""{"schemaVersion":2,"""))
        assertTrue(json.contains("\"cooldownSec\":1.234"))
        assertEquals(listOf(rule), RuleStore.decode(json))
        assertEquals(json, RuleStore.encode(RuleStore.decode(json)))
    }

    @Test
    fun json_readsLegacyV1() {
        val json = """{"schemaVersion":1,"rules":[{
            "id":"old","name":"Старое","enabled":true,
            "triggers":[{"type":"threshold","signal":"batteryTemp","op":"GT","value":30}],
            "conditions":[{"type":"cmp","signal":"speed","op":"LE","value":1}],
            "actions":[{"type":"notify","text":"ok"}],
            "cooldownMs":7000,"maxPerHour":3
        }]}"""
        val rule = RuleStore.decode(json).single()
        assertEquals(7000L, rule.cooldownMs)
        assertEquals(0.0, rule.hysteresis, 0.0)
        assertEquals(Condition.Compare("speed", CmpOp.LE, 1.0), rule.conditions.single())
    }

    @Test
    fun json_rejectsNewerSchema() {
        try {
            RuleStore.decode("""{"schemaVersion":${RuleStore.SCHEMA_VERSION + 1},"rules":[]}""")
            throw AssertionError("ожидалась ошибка версии схемы")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().isNotEmpty())
        }
    }

    @Test
    fun validator_acceptsNewConditionsAndRejectsUnknownSignals() {
        fun rule(c: Condition) = Rule(
            "r", "r", true, listOf(Trigger.Event(SystemEvent.READY)), listOf(c),
            listOf(Action.Notify("x")), 0L, 0
        )
        assertTrue(RuleValidator.validate(rule(Condition.TimeRange("07:00", "09:00"))).isEmpty())
        assertTrue(RuleValidator.validate(rule(Condition.GearP())).isEmpty())
        assertTrue(RuleValidator.validate(rule(Condition.Signal("0x21400248", CmpOp.GT, 0.5))).isEmpty())
        assertTrue(
            RuleValidator.validate(rule(Condition.Signal("0xdeadbeef", CmpOp.GT, 0.5)))
                .single().contains("неизвестный сигнал")
        )
        assertTrue(
            RuleValidator.validate(
                Rule("r", "r", true, listOf(Trigger.Event(SystemEvent.READY)), emptyList(),
                    listOf(Action.Notify("x")), 0L, 0, hysteresis = 99.0)
            ).single().contains("гистерезис")
        )
    }
}
