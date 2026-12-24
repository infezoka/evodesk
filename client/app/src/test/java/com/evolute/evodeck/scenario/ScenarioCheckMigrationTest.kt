package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalTime

/**
 * 1.80: миграция старых копий пресетов, «люк и шторка» вместо окон, кнопка «Проверить»
 * (диагностика + реальный запуск), журнал срабатываний, переживающий перезапуск.
 */
class ScenarioCheckMigrationTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val pack: ScenarioPresetPack by lazy {
        ScenarioPresets.parse(moduleFile("src/main/assets/scenario-presets.json").readText())
    }

    private fun legacy(id: String, pick: (Rule) -> Boolean = { true }): Rule =
        pack.legacy[id].orEmpty().first(pick)

    // ------------------------------------------------------------------ миграция

    @Test
    fun legacy_containsUserVisibleOldCopies() {
        // Ровно та копия, что у пользователя на скриншоте 1.79.
        val heat = legacy("preset.seat.heat.driver")
        assertEquals("Подогрев водителя по посадке и холоду", heat.name)
        assertTrue(heat.triggers.any { it.signalKey == "0x21400248" })
        val lock = legacy("preset.lock.close") { r -> r.actions.any { (it as? Action.Feature)?.feature == "window.fl" } }
        assertEquals("Закрыл машину — люк и окна", lock.name)
        // Текущая версия в legacy не входит — иначе миграция крутилась бы по кругу.
        pack.presets.forEach { p ->
            assertTrue(p.rule.id, pack.legacy[p.rule.id].orEmpty().none { it.copy(enabled = false) == p.rule })
        }
    }

    @Test
    fun migrate_replacesUnmodifiedOldCopiesKeepsEnabledAndOrder() {
        val user = listOf(
            legacy("preset.seat.heat.driver").copy(enabled = true),
            Rule("mine", "моё", true, listOf(Trigger.Event(SystemEvent.TIME)), emptyList(), listOf(Action.Notify("x"))),
            legacy("preset.lock.close").copy(enabled = true),
            pack.byId("preset.unlock.parked")!!.rule.copy(enabled = true)
        )
        val m = ScenarioPresets.migrate(user, pack)
        assertEquals(listOf("preset.seat.heat.driver", "preset.lock.close"), m.updated)
        assertEquals(user.map { it.id }, m.rules.map { it.id })
        assertTrue("включённые остались включёнными", m.rules.all { it.enabled })
        val heat = m.rules[0]
        assertEquals(pack.byId("preset.seat.heat.driver")!!.rule.copy(enabled = true), heat)
        assertTrue("масса сиденья ушла", (heat.conditions.flatMap { it.signals() } + heat.triggers.mapNotNull { it.signalKey })
            .none { it == "0x21400248" })
        val lock = m.rules[2]
        val features = lock.actions.filterIsInstance<Action.Feature>().map { it.feature }
        assertEquals(listOf("sunroof.close_if_open", "sunshade.close"), features)
        assertEquals("правило пользователя не тронуто", user[1], m.rules[1])
        assertEquals("актуальный пресет не тронут", user[3], m.rules[3])

        val again = ScenarioPresets.migrate(m.rules, pack)
        assertTrue("повторная миграция ничего не меняет", again.updated.isEmpty())
        assertEquals(m.rules, again.rules)
        assertEquals("без дублей", again.rules.size, again.rules.map { it.id }.distinct().size)
    }

    @Test
    fun migrate_keepsUserModifiedCopy() {
        val edited = legacy("preset.seat.heat.driver").copy(name = "Мой подогрев", enabled = true)
        val m = ScenarioPresets.migrate(listOf(edited), pack)
        assertTrue(m.updated.isEmpty())
        assertEquals(edited, m.rules.single())
        val cooldown = legacy("preset.lock.close").copy(cooldownMs = 1_000)
        assertTrue(ScenarioPresets.migrate(listOf(cooldown), pack).updated.isEmpty())
    }

    /** Миграция через файл правил: после «ребута» (новый RuleFiles) правила новые и включены. */
    @Test
    fun migrate_persistsAcrossRestart() {
        val dir = Files.createTempDirectory("scn").toFile()
        try {
            val f = File(dir, "scenarios_p1.json")
            val b = File(dir, "scenarios_p1.bak.json")
            val old = listOf(
                legacy("preset.seat.heat.driver").copy(enabled = true),
                legacy("preset.lock.close").copy(enabled = true)
            )
            assertTrue(RuleFiles(f, b).save(old))

            // Старт рантайма: load → migrate → save (как ScenarioRepository.migratePresets).
            val files = RuleFiles(f, b)
            val m = ScenarioPresets.migrate(files.load(), pack)
            assertEquals(2, m.updated.size)
            assertTrue(files.save(m.rules))

            // «Ребут»: новый экземпляр, файл читается заново.
            val after = RuleFiles(f, b).load()
            assertEquals(m.rules, after)
            assertTrue(after.all { it.enabled })
            assertTrue(ScenarioPresets.migrate(after, pack).updated.isEmpty())
            // Движок принимает обновлённые правила (не отклоняет).
            assertTrue(ScenarioEngine().setRules(after).isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ люк и шторка

    @Test
    fun lockClose_closesSunroofAndShadeNotWindows() {
        val lock = pack.byId("preset.lock.close")!!
        assertTrue(lock.rule.actions.filterIsInstance<Action.Feature>().none { it.feature.startsWith("window.") })
        assertFalse(lock.description.contains("окна и люк"))

        val sink = object : ActionSink {
            val done = ArrayList<String>()
            override fun execute(ruleId: String, action: Action): Boolean {
                done += (action as Action.Feature).feature
                return true
            }
        }
        val e = ScenarioEngine(sink).also { assertTrue(it.setRules(listOf(lock.rule.copy(enabled = true))).isEmpty()) }
        e.tick(0, mapOf("0x2140045a" to 1.0, "0x214028c2" to 0.0))
        e.tick(1_000, mapOf("0x2140045a" to 2.0, "0x214028c2" to 0.0))
        assertEquals(listOf("sunroof.close_if_open", "sunshade.close"), sink.done)
    }

    @Test
    fun sunroofDecision_closesOnlyWhenNeeded() {
        val d = ScenarioFeatures
        assertEquals(ScenarioFeatures.CloseDecision.CLOSE, d.sunroofDecision(2.0))
        assertEquals(ScenarioFeatures.CloseDecision.CLOSE_UNSURE, d.sunroofDecision(null))
        assertEquals(ScenarioFeatures.CloseDecision.CLOSE_UNSURE, d.sunroofDecision(Double.NaN))
        // Пока статус не подтверждён на машине, 0 не останавливает закрытие (датчик мог быть «немым»).
        assertEquals(ScenarioFeatures.CloseDecision.CLOSE_UNSURE, d.sunroofDecision(0.0, statusVerified = false))
        assertEquals(ScenarioFeatures.CloseDecision.SKIP_CLOSED, d.sunroofDecision(0.0, statusVerified = true))
    }

    @Test
    fun sunroofAndShade_features() {
        val roof = ScenarioFeatures.byId(ScenarioFeatures.SUNROOF_CLOSE_IF_OPEN)!!
        // Люк закрывается адаптерным ключом положения (как штатный адаптер), не CarProperty 0x21400291.
        assertNull(ScenarioFeatures.fifoLine(roof, 0.0))
        assertEquals(listOf("set", "ID_VCH_ROOF_POSITION", "0"), ScenarioFeatures.adapterArgs(roof, 0.0))
        assertEquals(FeatureAvailability.CANDIDATE, roof.availability)
        val shade = ScenarioFeatures.byId(ScenarioFeatures.SUNSHADE_CLOSE)!!
        // штатный адаптер закрывает шторку командой "2" ("0" адаптер принимал без движения шторки).
        assertEquals(listOf("set", "ID_VCH_ROOF_SUNSHADER_OPEN", "2"), ScenarioFeatures.adapterArgs(shade, 0.0))
        assertNull(ScenarioFeatures.fifoLine(shade, 0.0))
        // Люк и шторка идут через адаптер — подтверждение владельца климата им не нужно.
        val r = Rule("r", "r", true, listOf(Trigger.Event(SystemEvent.TIME)), emptyList(),
            listOf(Action.Feature(roof.id, 0.0), Action.Feature(shade.id, 0.0)))
        assertTrue(ScenarioSafety.ownerBlocked(r, ownerConfirmed = false).isEmpty())
    }

    @Test
    fun adapterMapping_referenceKeys() {
        fun args(id: String, v: Double) = ScenarioFeatures.adapterArgs(ScenarioFeatures.byId(id)!!, v)
        // Сохранённые правила (doors.unlock=1.0, люк/шторка=0.0) остаются валидными.
        val unlock = ScenarioFeatures.byId("doors.unlock")!!
        assertTrue(ScenarioFeatures.accepts(unlock, 1.0))
        assertEquals("Выполнить", ScenarioFeatures.valueOf(unlock, 1.0)!!.label)
        assertEquals(listOf("set", "ID_VCH_DRIVER_DOOR_LOCK_STATUS", "0"), args("doors.unlock", 1.0))
        assertNull(ScenarioFeatures.fifoLine(unlock, 1.0))
        assertEquals(listOf("set", "ID_VCH_ROOF_POSITION", "0"), args("sunroof.close", 0.0))
        assertEquals(listOf("set", "ID_VCH_ROOF_POSITION", "0"), args("sunroof.close_if_open", 0.0))
        assertEquals(listOf("set", "ID_VCH_ROOF_SUNSHADER_OPEN", "2"), args("sunshade.close", 0.0))
        // Значение старого правила не влияет на команду — всегда «закрыть» = "2".
        assertEquals(listOf("set", "ID_VCH_ROOF_SUNSHADER_OPEN", "2"), args("sunshade.close", 1.0))
        listOf("sunroof.close", "sunroof.close_if_open", "sunshade.close").forEach {
            assertTrue(it, ScenarioFeatures.accepts(ScenarioFeatures.byId(it)!!, 0.0))
        }
        // Без fixedValue уходит целое значение сценария.
        val plain = ScenarioFeature("x", FeatureCategory.DOORS, "x", FeatureIcon.WINDOW,
            FeatureCommand.Adapter("K"), listOf(FeatureValue(3.0, "3")))
        assertEquals(listOf("set", "K", "3"), ScenarioFeatures.adapterArgs(plain, 3.0))
        // Запирание пока клавишей через FIFO.
        assertTrue(ScenarioFeatures.fifoLine(ScenarioFeatures.byId("doors.lock")!!, 1.0)!!.startsWith("p 0x21400341 "))
    }

    // ------------------------------------------------------------------ «Проверить»

    private class DetailSink(private val results: Map<String, Pair<Boolean, String?>>) : ActionSink {
        val calls = ArrayList<Action>()
        private var last: String? = null
        override fun execute(ruleId: String, action: Action): Boolean {
            calls += action
            val key = (action as? Action.Feature)?.feature ?: action.describe()
            if (key == "boom") throw IllegalStateException("сокет закрыт")
            val (ok, detail) = results[key] ?: (true to null)
            last = detail
            return ok
        }
        override fun lastDetail(): String? = last
    }

    @Test
    fun runActions_executesEveryStepAndReportsReasons() {
        val rule = Rule(
            "preset.lock.close", "Закрыл машину", false, listOf(Trigger.Event(SystemEvent.TIME)), emptyList(),
            listOf(
                Action.Feature("sunroof.close_if_open", 0.0),
                Action.Wait(1_500),
                Action.Feature("sunshade.close", 0.0),
                Action.Notify("готово")
            )
        )
        val sink = DetailSink(
            mapOf(
                "sunroof.close_if_open" to (true to "закрытие люка отправлено (статус люка 1)"),
                "sunshade.close" to (false to "Шторка люка: закрыть — непроверенная команда выключена")
            )
        )
        val slept = ArrayList<Long>()
        val progress = ArrayList<Int>()
        var t = 0L
        val steps = ScenarioCheck.runActions(rule, sink, onStep = { progress += it.index }, sleep = { slept += it }, clock = { t += 10; t })
        assertEquals("выключенное правило тоже запускается вручную", 3, sink.calls.size)
        assertEquals(listOf(0, 1, 2, 3), progress)
        assertEquals(listOf(1_500L), slept)
        assertEquals(listOf(true, true, false, true), steps.map { it.ok })
        assertEquals("закрытие люка отправлено (статус люка 1)", steps[0].detail)
        assertTrue(steps[2].detail.contains("непроверенная команда выключена"))
        assertEquals("выполнено", steps[3].detail)

        val entry = ScenarioCheck.toEntry(steps, 42L)
        assertTrue(entry.manual)
        assertFalse(entry.ok)
        assertTrue(entry.lines[2].contains(" не выполнено — "))
    }

    @Test
    fun runActions_exceptionAndSetSignalDoNotStopTheRest() {
        val rule = Rule(
            "r", "r", true, listOf(Trigger.Event(SystemEvent.TIME)), emptyList(),
            listOf(Action.Feature("boom", 1.0), Action.SetSignal("speed", 1.0), Action.Notify("x"))
        )
        val sink = DetailSink(emptyMap())
        val steps = ScenarioCheck.runActions(rule, sink, sleep = {})
        assertEquals(listOf(false, false, true), steps.map { it.ok })
        assertEquals("ошибка: сокет закрыт", steps[0].detail)
        assertTrue(steps[1].detail.contains("запрещена"))
        assertEquals("SetSignal в исполнитель не уходит", 2, sink.calls.size)
        assertTrue(ScenarioCheck.toEntry(listOf(steps[2]), 1L).ok)
    }

    @Test
    fun engine_skippedLineCarriesSinkReason() {
        val rule = Rule("r", "r", true, listOf(Trigger.Event(SystemEvent.TIME)), emptyList(), listOf(Action.Feature("seat.heat.fl", 2.0)))
        val sink = DetailSink(mapOf("seat.heat.fl" to (false to "управление климатом не подтверждено владельцем")))
        val e = ScenarioEngine(sink).also { it.setRules(listOf(rule)) }
        e.tick(0, emptyMap(), listOf(EngineEvent(SystemEvent.TIME, "12:00")))
        val line = e.lastSkipped.single()
        assertTrue(line, line.endsWith("не выполнено — управление климатом не подтверждено владельцем"))
        assertTrue(ScenarioTiming.isJournalWorthy(line))
    }

    @Test
    fun inspect_showsWhatBlocksTheRule() {
        val rule = pack.byId("preset.unlock.parked")!!.rule
        // P, стоим, но двери не заперты (замок 1) → одно условие ложно.
        val values = mapOf("0x21400149" to 15.0, "speed" to 0.0, "0x214028c2" to 0.0, "0x2140045a" to 1.0)
        val c = ScenarioCheck.inspect(rule, values, LocalTime.NOON)
        assertEquals(listOf(CheckState.WAIT, CheckState.OK), c.triggers.map { it.state })
        assertEquals("All раскрыт до листьев", 3, c.conditions.size)
        assertEquals(listOf(CheckState.OK, CheckState.OK, CheckState.NO), c.conditions.map { it.state })
        assertEquals(1.0, c.conditions[2].value!!, 1e-9)
        assertFalse(c.conditionsOk)

        val locked = ScenarioCheck.inspect(rule, values + ("0x2140045a" to 2.0), LocalTime.NOON)
        assertTrue(locked.conditionsOk)

        val empty = ScenarioCheck.inspect(rule, emptyMap(), LocalTime.NOON)
        assertEquals(CheckState.NO_DATA, empty.triggers[1].state)
        assertTrue(empty.conditions.all { it.state == CheckState.NO_DATA })
    }

    // ------------------------------------------------------------------ журнал срабатываний

    @Test
    fun ruleActivity_survivesRestartViaJson() {
        val a = RuleActivity()
        a.record(listOf("r1: Feature(seat.heat.fl=2.0)"), listOf("r2: Feature(doors.unlock=1.0) не выполнено — выключено"), 1_000L)
        a.recordManual("r3", RuleActivity.Entry(2_000L, true, listOf("Notify(x) — выполнено")))
        val json = a.encode()

        val b = RuleActivity()
        b.restore(json)
        assertEquals(a.snapshot(), b.snapshot())
        assertTrue(b.get("r3")!!.manual)
        assertFalse(b.get("r2")!!.ok)

        // Свежая запись процесса не перетирается старой из файла.
        val c = RuleActivity()
        c.recordManual("r1", RuleActivity.Entry(5_000L, false, listOf("x")))
        c.restore(json)
        assertEquals(5_000L, c.get("r1")!!.atMs)

        val broken = RuleActivity().also { it.restore("{не json") }
        assertTrue(broken.snapshot().isEmpty())
        val v0 = broken.version
        broken.record(emptyList(), listOf("r: COOLDOWN"), 1L)
        assertEquals("COOLDOWN не пишется и файл не трогает", v0, broken.version)
    }
}
