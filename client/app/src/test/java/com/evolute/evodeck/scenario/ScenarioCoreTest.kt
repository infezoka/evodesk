package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Тесты чистого ядра сценариев: триггеры, лимиты, Wait/cooldown, циклы, JSON. */
class ScenarioCoreTest {

    // --- помощники ---

    private fun v(vararg kv: Pair<String, Number>): Map<String, Double> =
        kv.associate { it.first to it.second.toDouble() }

    private fun ev(kind: SystemEvent, arg: String? = null) = listOf(EngineEvent(kind, arg))

    private fun engine(vararg rules: Rule, limit: Int = 30, sink: ActionSink = ActionSink.DRY_RUN) =
        ScenarioEngine(sink, limit).also { assertEquals(emptyMap<String, List<String>>(), it.setRules(rules.toList())) }

    private fun eventRule(
        id: String,
        actions: List<Action>,
        cooldownMs: Long = 0L,
        maxPerHour: Int = 0,
        kind: SystemEvent = SystemEvent.BOOT_READY
    ) = Rule(id, id, true, listOf(Trigger.Event(kind)), emptyList(), actions, cooldownMs, maxPerHour)

    /** Правило smoke-теста: batteryTemp > 40, гистерезис 2, debounce 1 с, cooldown 10 с, 2/ч. */
    private val hot = Rule(
        "hot", "Hot", true,
        listOf(Trigger.Threshold("batteryTemp", CmpOp.GT, 40.0, 2.0, 1000L)),
        emptyList(), listOf(Action.Notify("hot!")), 10_000L, 2
    )

    /** Правило smoke-теста: переход в P при скорости ≤ 1 → пауза, Wait 2 с, навигатор. */
    private val park = Rule(
        "park", "Park", true,
        listOf(Trigger.Change("gear", 1.0)),
        listOf(Condition.Compare("speed", CmpOp.LE, 1.0)),
        listOf(Action.Media(MediaCommand.PAUSE), Action.Wait(2000), Action.LaunchApp("com.example.nav")),
        0L, 0
    )

    private fun writer(id: String, trigger: String, writes: String) = Rule(
        id, id, true, listOf(Trigger.Change(trigger, 1.0)), emptyList(),
        listOf(Action.SetSignal(writes, 1.0)), 0L, 0
    )

    // --- перенесено из smoke: Threshold ---

    @Test
    fun smoke_thresholdLifecycle() {
        val e = engine(hot)
        assertTrue("нет срабатывания на первом значении", e.tick(0, v("batteryTemp" to 45)).isEmpty())
        assertTrue("ещё не взведён", e.tick(500, v("batteryTemp" to 45)).isEmpty())
        e.tick(1000, v("batteryTemp" to 37)) // ниже 38 → взвод
        assertTrue("debounce начался", e.tick(1100, v("batteryTemp" to 41)).isEmpty())
        assertTrue("debounce 400 мс", e.tick(1500, v("batteryTemp" to 41)).isEmpty())
        assertEquals(listOf("hot: Notify(hot!)"), e.tick(2100, v("batteryTemp" to 41)))
        assertEquals(RuleState.COOLDOWN, e.state("hot"))
        e.tick(2500, v("batteryTemp" to 39)) // не ниже 38 → нет взвода
        assertTrue("гистерезис", e.tick(3600, v("batteryTemp" to 42)).isEmpty())
        e.tick(13000, v("batteryTemp" to 30))
        assertEquals(RuleState.ARMED, e.state("hot"))
        e.tick(13100, v("batteryTemp" to 41))
        assertEquals(1, e.tick(14200, v("batteryTemp" to 41)).size)
        e.tick(30000, v("batteryTemp" to 30))
        e.tick(30100, v("batteryTemp" to 41))
        assertTrue("maxPerHour=2", e.tick(31200, v("batteryTemp" to 41)).isEmpty())
        assertTrue(e.lastSkipped.single().contains("лимит 2/ч"))
    }

    // --- перенесено из smoke: Change + условие + Wait ---

    @Test
    fun smoke_changeConditionWait() {
        val e = engine(park)
        assertTrue("нет Change на первом значении", e.tick(0, v("gear" to 1, "speed" to 0)).isEmpty())
        e.tick(100, v("gear" to 3, "speed" to 0))
        assertEquals(listOf("park: Media(PAUSE)"), e.tick(200, v("gear" to 1, "speed" to 0)))
        assertEquals(RuleState.FIRED, e.state("park"))
        assertTrue("ещё ждём", e.tick(1000, v("gear" to 1, "speed" to 0)).isEmpty())
        assertEquals(listOf("park: LaunchApp(com.example.nav)"), e.tick(2300, v("gear" to 1, "speed" to 0)))
        e.tick(2400, v("gear" to 3, "speed" to 5))
        assertTrue("ложное условие блокирует", e.tick(2500, v("gear" to 1, "speed" to 5)).isEmpty())
    }

    @Test
    fun smoke_eventFires() {
        val e = engine(eventRule("boot", listOf(Action.Capability("cluster", true))))
        assertEquals(listOf("boot: Capability(cluster=on)"), e.tick(0, v(), ev(SystemEvent.BOOT_READY)))
    }

    @Test
    fun smoke_eventArgMustMatch() {
        val r = Rule("t", "t", true, listOf(Trigger.Event(SystemEvent.TIME, "07:30")), emptyList(),
            listOf(Action.Notify("утро")), 0L, 0)
        val e = engine(r)
        assertTrue(e.tick(0, v(), ev(SystemEvent.TIME, "07:29")).isEmpty())
        assertEquals(1, e.tick(1, v(), ev(SystemEvent.TIME, "07:30")).size)
    }

    @Test
    fun smoke_globalLimit() {
        val spam = eventRule("spam", listOf(Action.Notify("a"), Action.Notify("b"), Action.Notify("c")),
            kind = SystemEvent.TIME)
        val e = engine(spam, limit = 5)
        val total = (0 until 5).sumOf { e.tick(it * 1000L, v(), ev(SystemEvent.TIME, "08:00")).size }
        assertEquals(5, total)
    }

    @Test
    fun smoke_cycleOfThree() {
        val w1 = Rule("w1", "W1", true, listOf(Trigger.Change("climate", 22.0)), emptyList(),
            listOf(Action.SetSignal("climate", 23.0)), 0L, 0)
        val w2 = Rule("w2", "W2", true, listOf(Trigger.Change("soc", 50.0)), emptyList(),
            listOf(Action.SetSignal("climate", 23.0)), 0L, 0)
        val w3 = Rule("w3", "W3", true, listOf(Trigger.Change("climate", 23.0)), emptyList(),
            listOf(Action.SetSignal("soc", 50.0)), 0L, 0)
        assertEquals(listOf("w1", "w2", "w3"), CycleDetector.findCycles(listOf(w1, w2, w3, hot)))

        val rej = ScenarioEngine().setRules(listOf(w1, hot))
        assertTrue(rej.containsKey("w1"))
        assertFalse(rej.containsKey("hot"))
    }

    @Test
    fun smoke_jsonRoundtripAndErrors() {
        val cx = Rule(
            "cx", "Сложное \"имя\"\n", false,
            listOf(
                Trigger.Threshold("soc", CmpOp.LT, 20.5, 1.0, 3000L),
                Trigger.Event(SystemEvent.TIME, "07:30"),
                Trigger.Change("gear", 4.0, 1.0)
            ),
            listOf(Condition.Any(listOf(
                Condition.Not(Condition.Compare("speed", CmpOp.GT, 0.0)),
                Condition.All(emptyList())
            ))),
            listOf(Action.SetSignal("climate", 21.5), Action.Wait(100), Action.Capability("x", false)),
            1234L, 7
        )
        val all = listOf(hot, park, eventRule("boot", listOf(Action.Capability("cluster", true))), cx)
        assertEquals(all, RuleStore.decode(RuleStore.encode(all)))
        assertRejected("""{"schemaVersion":3,"rules":[]}""")
        assertRejected("""{"schemaVersion":1,"rules":[{"id":1}]}""")
    }

    // --- SetSignal: запись запрещена ---

    @Test
    fun setSignal_catalogIsReadOnly() {
        assertTrue(SignalCatalog.ALL.none { it.writable })
        assertFalse(SignalCatalog.isWritable("climate"))
        assertFalse(SignalCatalog.isWritable("nope"))
    }

    @Test
    fun setSignal_readOnlyRejectedAndNeverExecuted() {
        val executed = ArrayList<Action>()
        val sink = ActionSink { _, a -> executed += a; true }
        val bad = eventRule("bad", listOf(Action.Notify("до"), Action.SetSignal("climate", 22.0)))
        val ok = eventRule("ok", listOf(Action.Notify("ok")))
        val e = ScenarioEngine(sink)

        val rej = e.setRules(listOf(bad, ok))
        assertEquals(setOf("bad"), rej.keys)
        assertTrue(rej.getValue("bad").any { it.contains("только для чтения") })
        assertEquals(RuleState.DISABLED, e.state("bad"))

        assertEquals(listOf("ok: Notify(ok)"), e.tick(0, v(), ev(SystemEvent.BOOT_READY)))
        assertEquals(listOf<Action>(Action.Notify("ok")), executed)
        assertTrue(e.lastSkipped.isEmpty())
    }

    @Test
    fun setSignal_validatorReasons() {
        fun errs(a: Action) = RuleValidator.validate(eventRule("r", listOf(a)))
        assertTrue(errs(Action.SetSignal("climate", 22.0)).single().contains("только для чтения"))
        assertTrue(errs(Action.SetSignal("warp", 1.0)).single().contains("неизвестный сигнал"))
        assertTrue(errs(Action.LaunchApp("rm -rf /")).single().startsWith("приложения"))
        assertTrue(errs(Action.Wait(RuleValidator.MAX_WAIT_MS + 1)).single().startsWith("пауза"))
        assertTrue(errs(Action.Notify("ok")).isEmpty())
    }

    // --- CycleDetector ---

    @Test
    fun cycle_twoRulesFound() {
        val a = writer("A", trigger = "flSeatHeat", writes = "flSeatVent")
        val b = writer("B", trigger = "flSeatVent", writes = "flSeatHeat")
        assertEquals(listOf("A", "B"), CycleDetector.findCycles(listOf(a, b)))
        assertEquals(mapOf("A" to setOf("B"), "B" to setOf("A")), CycleDetector.graph(listOf(a, b)))
    }

    @Test
    fun cycle_chainIsNotACycle() {
        val a = writer("A", trigger = "flSeatHeat", writes = "flSeatVent")
        val b = writer("B", trigger = "flSeatVent", writes = "frSeatHeat")
        val c = writer("C", trigger = "frSeatHeat", writes = "soc")
        assertTrue(CycleDetector.findCycles(listOf(a, b, c)).isEmpty())
    }

    @Test
    fun cycle_writeToConditionSignalIsNotACycle() {
        val a = Rule("A", "A", true, listOf(Trigger.Change("flSeatHeat", 1.0)),
            listOf(Condition.Compare("flSeatVent", CmpOp.GT, 0.0)), listOf(Action.SetSignal("flSeatVent", 1.0)), 0L, 0)
        val b = Rule("B", "B", true, listOf(Trigger.Event(SystemEvent.READY)),
            emptyList(), listOf(Action.SetSignal("flSeatHeat", 1.0)), 0L, 0)
        assertTrue(CycleDetector.findCycles(listOf(a, b)).isEmpty())
    }

    @Test
    fun cycle_selfLoopAndDisabledRulesCount() {
        val self = writer("S", trigger = "flSeatHeat", writes = "flSeatHeat")
        val a = writer("A", trigger = "flSeatVent", writes = "frSeatHeat").copy(enabled = false)
        val b = writer("B", trigger = "frSeatHeat", writes = "flSeatVent")
        val clean = writer("X", trigger = "soc", writes = "fuel")
        assertEquals(listOf("A", "B", "S"), CycleDetector.findCycles(listOf(self, a, b, clean)))
    }

    // --- RuleStore ---

    @Test
    fun store_roundtripKeepsRulesAndSchemaVersion() {
        val rules = listOf(hot, park, writer("w", "flSeatHeat", "flSeatVent"))
        val json = RuleStore.encode(rules)
        assertTrue(json.startsWith("""{"schemaVersion":${RuleStore.SCHEMA_VERSION},"""))
        assertEquals(rules, RuleStore.decode(json))
        assertEquals("повторная запись стабильна", json, RuleStore.encode(RuleStore.decode(json)))
        assertEquals(emptyList<Rule>(), RuleStore.decode(RuleStore.encode(emptyList())))
    }

    @Test
    fun store_unicodeAndEscapes() {
        val r = eventRule("u", listOf(Action.Notify("Тёплый \\ \"салон\"\t\u0001 ✓")))
        assertEquals(listOf(r), RuleStore.decode(RuleStore.encode(listOf(r))))
        val parsed = RuleStore.decode(
            """{ "schemaVersion" : 1, "rules" : [ { "id":"e", "triggers":[{"type":"event","kind":"READY"}],
               "actions":[{"type":"notify","text":"Привет"}] } ] }"""
        ).single()
        assertEquals(Action.Notify("Привет"), parsed.actions.single())
        assertEquals("e", parsed.name) // имя по умолчанию = id
        assertEquals(5_000L, parsed.cooldownMs)
    }

    @Test
    fun store_rejectsUnsupportedSchemaAndGarbage() {
        assertRejected("""{"schemaVersion":${RuleStore.SCHEMA_VERSION + 1},"rules":[]}""")
        assertRejected("""{"schemaVersion":0,"rules":[]}""")
        assertRejected("""{"rules":[]}""")
        assertRejected("""[]""")
        assertRejected("""{"schemaVersion":1,"rules":[]} x""")
        assertRejected("""{"schemaVersion":1,"rules":[""")
        assertRejected("""{"schemaVersion":1,"rules":[{"id":"r","triggers":[{"type":"magic"}],"actions":[]}]}""")
        assertRejected("""{"schemaVersion":1,"rules":[{"id":"r","triggers":[],"actions":[{"type":"media","command":"EJECT"}]}]}""")
    }

    private fun assertRejected(json: String) {
        try {
            RuleStore.decode(json)
            fail("ожидалась ошибка: $json")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().isNotEmpty())
        }
    }

    // --- Threshold: debounce и гистерезис ---

    @Test
    fun threshold_debounceResetsOnDip() {
        val e = engine(hot)
        e.tick(0, v("batteryTemp" to 30))
        e.tick(100, v("batteryTemp" to 41))
        e.tick(600, v("batteryTemp" to 39)) // провал — таймер сброшен
        e.tick(700, v("batteryTemp" to 41))
        assertTrue("с 100 мс прошло > 1 с, но был провал", e.tick(1600, v("batteryTemp" to 41)).isEmpty())
        assertEquals(1, e.tick(1700, v("batteryTemp" to 41)).size)
    }

    @Test
    fun threshold_noChatterInsideHysteresisBand() {
        val r = hot.copy(cooldownMs = 0L, maxPerHour = 0)
        val e = engine(r)
        e.tick(0, v("batteryTemp" to 30))
        e.tick(100, v("batteryTemp" to 41))
        assertEquals(1, e.tick(1100, v("batteryTemp" to 41)).size)
        var fired = 0
        var t = 1200L
        repeat(20) { i ->
            val x = if (i % 2 == 0) 38.5 else 45.0 // колебания в полосе (38, 45]
            fired += e.tick(t, v("batteryTemp" to x)).size
            t += 2000
        }
        assertEquals("дребезг в полосе гистерезиса", 0, fired)
        e.tick(t, v("batteryTemp" to 37.9))
        e.tick(t + 100, v("batteryTemp" to 41))
        assertEquals(1, e.tick(t + 1100, v("batteryTemp" to 41)).size)
    }

    @Test
    fun threshold_lessThanMirrorsGreaterThan() {
        val low = Rule("low", "low", true, listOf(Trigger.Threshold("soc", CmpOp.LT, 20.0, 1.0, 0L)),
            emptyList(), listOf(Action.Notify("заряд")), 0L, 0)
        val e = engine(low)
        assertTrue(e.tick(0, v("soc" to 15)).isEmpty()) // первое значение
        e.tick(1, v("soc" to 20.5)) // не выше 21 — не взведён
        assertTrue(e.tick(2, v("soc" to 19)).isEmpty())
        e.tick(3, v("soc" to 21.5))
        assertEquals(1, e.tick(4, v("soc" to 19.9)).size) // debounce 0 — сразу
        assertTrue(e.tick(5, v("soc" to 19.0)).isEmpty())
    }

    // --- maxPerHour и глобальный лимит ---

    @Test
    fun maxPerHour_slidingWindow() {
        val e = engine(eventRule("r", listOf(Action.Notify("x")), maxPerHour = 2))
        fun fire(t: Long) = e.tick(t, v(), ev(SystemEvent.BOOT_READY)).size
        assertEquals(1, fire(0))
        assertEquals(1, fire(1_000))
        assertEquals(0, fire(2_000))
        assertTrue(e.lastSkipped.single().contains("лимит 2/ч"))
        assertEquals("первое срабатывание вышло из окна", 1, fire(3_600_000))
        assertEquals(0, fire(3_600_500))
        assertEquals(1, fire(3_601_000))
    }

    @Test
    fun globalLimit_abortsSequenceAndSharedAcrossRules() {
        val r1 = eventRule("r1", listOf(Action.Notify("a"), Action.Notify("b"), Action.Notify("c")))
        val r2 = eventRule("r2", listOf(Action.Notify("d")))
        val e = engine(r1, r2, limit = 3)
        val boot = ev(SystemEvent.BOOT_READY)
        assertEquals(3, e.tick(0, v(), boot).size)
        assertTrue("r2 упирается в общий лимит", e.lastSkipped.single().startsWith("r2: глобальный лимит"))
        assertTrue("окно 60 с ещё не прошло", e.tick(59_999, v(), boot).isEmpty())
        assertEquals(listOf("r1: Notify(a)", "r1: Notify(b)", "r1: Notify(c)"), e.tick(60_000, v(), boot))
    }

    @Test
    fun globalLimit_cutsSequenceMidway() {
        val e = engine(eventRule("r", listOf(Action.Notify("a"), Action.Notify("b"), Action.Notify("c"))), limit = 2)
        assertEquals(listOf("r: Notify(a)", "r: Notify(b)"), e.tick(0, v(), ev(SystemEvent.BOOT_READY)))
        assertTrue(e.lastSkipped.single().contains("прервана"))
        assertEquals("остаток не выполняется позже", 0, e.tick(120_000, v()).size)
    }

    // --- Wait и cooldown ---

    @Test
    fun wait_defersRestAndCooldownStartsAfterCompletion() {
        val r = eventRule("w", listOf(Action.Notify("a"), Action.Wait(5_000), Action.Notify("b")), cooldownMs = 3_000)
        val e = engine(r)
        val boot = ev(SystemEvent.BOOT_READY)
        assertEquals(listOf("w: Notify(a)"), e.tick(0, v(), boot))
        assertEquals(RuleState.FIRED, e.state("w"))
        assertTrue(e.tick(1_000, v(), boot).isEmpty())
        assertTrue("повторный триггер во время FIRED", e.lastSkipped.single().endsWith("FIRED"))
        assertTrue(e.tick(4_999, v()).isEmpty())
        assertEquals(listOf("w: Notify(b)"), e.tick(5_000, v()))
        assertEquals(RuleState.COOLDOWN, e.state("w"))
        assertTrue("cooldown от конца, а не от старта", e.tick(7_000, v(), boot).isEmpty())
        assertTrue(e.lastSkipped.single().endsWith("COOLDOWN"))
        assertEquals(listOf("w: Notify(a)"), e.tick(8_000, v(), boot))
    }

    @Test
    fun wait_zeroDoesNotDefer() {
        val e = engine(eventRule("z", listOf(Action.Notify("a"), Action.Wait(0), Action.Notify("b"))))
        assertEquals(listOf("z: Notify(a)", "z: Notify(b)"), e.tick(0, v(), ev(SystemEvent.BOOT_READY)))
    }

    @Test
    fun waitAsLastActionStillCompletesToCooldown() {
        val e = engine(eventRule("w2", listOf(Action.Notify("a"), Action.Wait(5_000)), cooldownMs = 3_000))
        val boot = ev(SystemEvent.BOOT_READY)
        assertEquals(listOf("w2: Notify(a)"), e.tick(0, v(), boot))
        assertEquals(RuleState.FIRED, e.state("w2"))
        assertTrue(e.tick(5_000, v()).isEmpty())
        assertEquals(RuleState.COOLDOWN, e.state("w2"))
    }

    @Test
    fun sinkFailuresGoToSkipped() {
        val sink = ActionSink { _, a ->
            when ((a as Action.Notify).text) {
                "boom" -> throw IllegalStateException("нет сервиса")
                "no" -> false
                else -> true
            }
        }
        val e = engine(eventRule("s", listOf(Action.Notify("boom"), Action.Notify("no"), Action.Notify("ok"))), sink = sink)
        assertEquals(listOf("s: Notify(ok)"), e.tick(0, v(), ev(SystemEvent.BOOT_READY)))
        assertEquals(2, e.lastSkipped.size)
        assertTrue(e.lastSkipped[0].contains("нет сервиса"))
    }

    @Test
    fun clockGoingBackDoesNotRearmEarly() {
        val e = engine(eventRule("c", listOf(Action.Notify("x")), cooldownMs = 10_000))
        val boot = ev(SystemEvent.BOOT_READY)
        assertEquals(1, e.tick(100_000, v(), boot).size)
        assertTrue(e.tick(50_000, v(), boot).isEmpty())
        assertEquals(RuleState.COOLDOWN, e.state("c"))
    }

    // --- первое значение после подписки ---

    @Test
    fun firstValue_steadyStateNeverFires() {
        val change = Rule("c", "c", true, listOf(Trigger.Change("brake", 1.0)), emptyList(),
            listOf(Action.Notify("тормоз")), 0L, 0)
        val e = engine(hot, change)
        var fired = 0
        for (t in 0L..20_000L step 500) fired += e.tick(t, v("batteryTemp" to 50, "brake" to 1)).size
        assertEquals(0, fired)
    }

    @Test
    fun firstValue_afterSignalGap() {
        val change = Rule("c", "c", true, listOf(Trigger.Change("brake", 1.0)), emptyList(),
            listOf(Action.Notify("тормоз")), 0L, 0)
        val e = engine(hot.copy(cooldownMs = 0), change)
        e.tick(0, v("batteryTemp" to 30, "brake" to 0))
        e.tick(100, v()) // данные пропали
        assertTrue(e.tick(200, v("batteryTemp" to 50, "brake" to 1)).isEmpty())
        assertTrue(e.tick(5_000, v("batteryTemp" to 50, "brake" to 1)).isEmpty())
        e.tick(5_100, v("batteryTemp" to 30, "brake" to 0))
        assertEquals(1, e.tick(5_200, v("batteryTemp" to 30, "brake" to 1)).size)
    }

    @Test
    fun firstValue_unknownAndNaNIgnored() {
        val e = engine(hot)
        e.tick(0, v("batteryTemp" to 30))
        assertTrue(e.tick(100, mapOf("batteryTemp" to Double.NaN, "rocket" to 1.0)).isEmpty())
        // NaN = пропадание сигнала: триггер снова не взведён
        assertTrue(e.tick(200, v("batteryTemp" to 50)).isEmpty())
        assertTrue(e.tick(2_000, v("batteryTemp" to 50)).isEmpty())
    }

    @Test
    fun setRules_keepsStateOfUnchangedAndResetsChanged() {
        val e = engine(hot)
        e.tick(0, v("batteryTemp" to 30)) // взведён
        e.setRules(listOf(hot))
        e.tick(100, v("batteryTemp" to 41))
        assertEquals("неизменённое правило сохранило взвод", 1, e.tick(1_100, v("batteryTemp" to 41)).size)

        val e2 = engine(hot)
        e2.tick(0, v("batteryTemp" to 30))
        e2.setRules(listOf(hot.copy(name = "Hot 2")))
        e2.tick(100, v("batteryTemp" to 41))
        assertTrue("изменённое правило начинает с нуля", e2.tick(1_100, v("batteryTemp" to 41)).isEmpty())
    }

    @Test
    fun disabledAndDuplicateRules() {
        val e = ScenarioEngine()
        val dup = eventRule("d", listOf(Action.Notify("1")))
        val rej = e.setRules(listOf(dup, dup.copy(name = "другое"), eventRule("off", listOf(Action.Notify("x"))).copy(enabled = false)))
        assertTrue(rej.getValue("d").contains("дубликат id"))
        assertEquals(RuleState.DISABLED, e.state("off"))
        assertTrue(e.tick(0, v(), ev(SystemEvent.BOOT_READY)).isEmpty())
        assertEquals(null, e.state("missing"))
    }
}
