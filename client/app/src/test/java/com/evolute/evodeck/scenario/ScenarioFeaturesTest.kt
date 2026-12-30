package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Каталог функций автомобиля: состав, маппинг в команды, сериализация и валидация. */
class ScenarioFeaturesTest {

    private fun engine(vararg rules: Rule, sink: ActionSink = ActionSink.DRY_RUN) =
        ScenarioEngine(sink).also { assertEquals(emptyMap<String, List<String>>(), it.setRules(rules.toList())) }

    private fun eventRule(id: String, actions: List<Action>) =
        Rule(id, id, true, listOf(Trigger.Event(SystemEvent.BOOT_READY)), emptyList(), actions, 0L, 0)

    // --- состав каталога ---

    @Test
    fun catalog_idsAreUniqueAndEveryCategoryHasFunctions() {
        assertEquals(ScenarioFeatures.ALL.size, ScenarioFeatures.ALL.map { it.id }.distinct().size)
        FeatureCategory.values().forEach { c ->
            assertTrue("пустая категория ${c.title}", ScenarioFeatures.byCategory(c).isNotEmpty())
        }
        assertNull(ScenarioFeatures.byId("nope"))
        assertNotNull(ScenarioFeatures.byId("climate.temp"))
    }

    @Test
    fun catalog_candidatesAreMarkedWithNotes() {
        ScenarioFeatures.ALL.filter { it.availability == FeatureAvailability.CANDIDATE }.forEach {
            assertTrue("${it.id}: нет пояснения", it.note.isNotBlank())
        }
        // Климат подтверждён на машине 2026-12-10 — без пометки «не проверено».
        listOf(
            "climate.temp", "climate.fan_up", "climate.fan_down", "climate.airflow",
            "climate.airlet", "climate.defrost", "climate.auto", "climate.ac"
        ).forEach { id ->
            assertEquals(id, FeatureAvailability.VERIFIED, ScenarioFeatures.byId(id)!!.availability)
        }
        val seats = ScenarioFeatures.byCategory(FeatureCategory.SEATS)
        assertEquals(8, seats.size)
        // Весь ряд проверен на машине: передний 2026-12-20, задний 2026-12-21.
        seats.forEach { s ->
            assertEquals(s.id, FeatureAvailability.VERIFIED, s.availability)
        }
        // + «Люк: закрыть, если открыт» и «Шторка люка: закрыть» (1.80).
        assertEquals(9, ScenarioFeatures.byCategory(FeatureCategory.DOORS).size)
    }

    @Test
    fun wheelHeat_verifiedAndMapped() {
        val f = ScenarioFeatures.byId("wheel.heat")!!
        assertEquals(FeatureCategory.STEERING, f.category)
        assertEquals(FeatureAvailability.VERIFIED, f.availability)
        assertEquals(FeatureIcon.SEAT_HEAT, f.icon)
        assertEquals(listOf(4.0, 1.0, 2.0, 3.0), f.values.map { it.value })
        assertEquals("s 0x214002c1 0 int 4", ScenarioFeatures.fifoLine(f, 4.0))
        assertEquals("s 0x214002c1 0 int 1", ScenarioFeatures.fifoLine(f, 1.0))
        assertEquals("s 0x214002c1 0 int 2", ScenarioFeatures.fifoLine(f, 2.0))
        assertEquals("s 0x214002c1 0 int 3", ScenarioFeatures.fifoLine(f, 3.0))
        assertEquals(4.0, ScenarioFeatures.revertValue(f, 2.0)!!, 0.0)
        assertEquals(1, ScenarioFeatures.byCategory(FeatureCategory.STEERING).size)
        assertEquals("Обогрев руля", ScenarioLabels.title(SignalCatalog.byKey("steerWheelHeat")!!))
    }

    @Test
    fun catalog_temperatureCoversWholeRange() {
        val t = ScenarioFeatures.byId("climate.temp")!!
        assertEquals(31, t.values.size)
        assertEquals(17.0, t.values.first().value, 1e-9)
        assertEquals(32.0, t.values.last().value, 1e-9)
        assertTrue(t.selectable)
        assertFalse(ScenarioFeatures.byId("climate.auto")!!.selectable)
    }

    // --- маппинг функция → команда ---

    @Test
    fun mapping_climateGoesToVerifiedProperties() {
        val temp = ScenarioFeatures.byId("climate.temp")!!
        assertEquals("s 0x21600285 0 float 22", ScenarioFeatures.fifoLine(temp, 22.0))
        assertEquals("s 0x21600285 0 float 22.5", ScenarioFeatures.fifoLine(temp, 22.5))

        val defrost = ScenarioFeatures.byId("climate.defrost")!!
        // Обдув стекла — клавиша-тумблер (2026-12-19); значение 1/0 — желаемое состояние,
        // нажатие одно и то же, решение «жать или нет» — по статусу (toggleDecision).
        assertEquals("p 0x21400366 1000", ScenarioFeatures.fifoLine(defrost, 1.0))
        assertEquals("p 0x21400366 1000", ScenarioFeatures.fifoLine(defrost, 0.0))
        assertTrue("старые правила =1 валидны", ScenarioFeatures.accepts(defrost, 1.0))
        assertTrue("старые правила =0 валидны", ScenarioFeatures.accepts(defrost, 0.0))

        assertEquals("p 0x2140035c 300", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("climate.fan_up")!!, 1.0))
        assertEquals("p 0x2140035d 300", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("climate.fan_down")!!, 1.0))
        // Те же удержания, что у карточки (CarPropTransport): обдув/забор/AUTO — 1 с, A/C — 300 мс.
        // Режим обдува — код режима с паузой и сбросом: через транспорт климата, не FIFO-строкой.
        val airflow = ScenarioFeatures.byId("climate.airflow")!!
        assertNull(ScenarioFeatures.fifoLine(airflow, 1.0))
        assertFalse("«стекло» не выставляется кодом — это climate.defrost", ScenarioFeatures.accepts(airflow, 3.0))
        assertFalse("ноги+стекло не выставляется", ScenarioFeatures.accepts(airflow, 5.0))
        assertEquals("p 0x21400367 1000", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("climate.airlet")!!, 1.0))
        assertEquals("p 0x2140035b 1000", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("climate.auto")!!, 1.0))
        assertEquals("p 0x21400359 300", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("climate.ac")!!, 1.0))
    }

    /** Каждое значение «режима обдува» в каталоге реально выставляется транспортом. */
    @Test
    fun airflow_everyCatalogValueHasTransportLines() {
        val airflow = ScenarioFeatures.byId(ScenarioFeatures.AIRFLOW)!!
        assertEquals(listOf(1.0, 4.0, 2.0), airflow.values.map { it.value })
        airflow.values.forEach { v ->
            assertNotNull(
                "${v.label}: нет кода режима",
                com.evolute.evodeck.core.climate.CarPropTransport.airflowLines(v.value.toInt().toString())
            )
        }
    }

    /** Обдув стекла в сценарии: 1/0 — включить/выключить, нажатие только при отличии. */
    @Test
    fun defrost_pressesOnlyWhenStateDiffers() {
        val d = ScenarioFeatures
        assertTrue(d.wantOn(1.0))
        assertFalse(d.wantOn(0.0))
        // Уже включён — «=1» ничего не нажимает (утренний сценарий не выключит обдув).
        assertEquals(ScenarioFeatures.ToggleDecision.SKIP, d.toggleDecision(current = true, want = true))
        assertEquals(ScenarioFeatures.ToggleDecision.SKIP, d.toggleDecision(current = false, want = false))
        assertEquals(ScenarioFeatures.ToggleDecision.PRESS, d.toggleDecision(current = false, want = true))
        assertEquals(ScenarioFeatures.ToggleDecision.PRESS, d.toggleDecision(current = true, want = false))
        // Статус неизвестен — не жмём вслепую.
        assertEquals(ScenarioFeatures.ToggleDecision.UNKNOWN, d.toggleDecision(current = null, want = true))
        assertEquals(ScenarioFeatures.ToggleDecision.UNKNOWN, d.toggleDecision(current = null, want = false))
    }

    /** Сиденья сценариев идут через общую очередь карточек: зона/канал совпадают с каталогом. */
    @Test
    fun seats_catalogMatchesSeatZones() {
        ScenarioFeatures.byCategory(FeatureCategory.SEATS).forEach { f ->
            val (zone, channel) = com.evolute.evodeck.core.seat.SeatZone.ofFeature(f.id)
                ?: throw AssertionError("${f.id}: нет зоны")
            assertEquals(f.id, (f.command as FeatureCommand.Write).id, zone.id(channel))
            assertEquals(f.id, f.values.map { it.value }, listOf(0.0, 1.0, 2.0, 3.0))
        }
    }

    @Test
    fun mapping_seatsAndWindowsGoToVendorProperties() {
        assertEquals("s 0x2140028d 0 int 3", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.heat.fl")!!, 3.0))
        assertEquals("s 0x2140028e 0 int 1", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.heat.fr")!!, 1.0))
        assertEquals("s 0x2140028f 0 int 2", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.vent.fl")!!, 2.0))
        assertEquals("s 0x21400290 0 int 0", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.vent.fr")!!, 0.0))
        assertEquals("s 0x214002b4 0 int 3", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.heat.rl")!!, 3.0))
        assertEquals("s 0x214002b5 0 int 3", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.heat.rr")!!, 3.0))
        assertEquals("s 0x214002b6 0 int 1", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.vent.rl")!!, 1.0))
        assertEquals("s 0x214002b7 0 int 1", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("seat.vent.rr")!!, 1.0))

        assertEquals("s 0x21400289 0 int 1", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("window.fl")!!, 1.0))
        assertEquals("s 0x2140028c 0 int 0", ScenarioFeatures.fifoLine(ScenarioFeatures.byId("window.rr")!!, 0.0))
    }

    @Test
    fun mapping_modesRemoved() {
        // Режимы движения / приоритет топлива убраны: SeresPlatformAdapter в cold app_process
        // их не применяет (support=false, actual=0).
        assertNull(ScenarioFeatures.byId("mode.drive_sport"))
        assertNull(ScenarioFeatures.byId("mode.fuel_priority"))
        assertNull(ScenarioFeatures.adapterArgs(ScenarioFeatures.byId("climate.temp")!!, 22.0))
    }

    @Test
    fun accepts_onlyCatalogValues() {
        val temp = ScenarioFeatures.byId("climate.temp")!!
        assertTrue(ScenarioFeatures.accepts(temp, 22.0))
        assertTrue(ScenarioFeatures.accepts(temp, 17.0))
        assertTrue(ScenarioFeatures.accepts(temp, 32.0))
        assertFalse("шаг 0.5 °C", ScenarioFeatures.accepts(temp, 22.3))
        assertFalse(ScenarioFeatures.accepts(temp, 16.5))
        assertFalse(ScenarioFeatures.accepts(temp, Double.NaN))

        val seat = ScenarioFeatures.byId("seat.heat.fl")!!
        assertTrue(ScenarioFeatures.accepts(seat, 3.0))
        assertFalse(ScenarioFeatures.accepts(seat, 4.0))

        val defrost = ScenarioFeatures.byId("climate.defrost")!!
        assertFalse(ScenarioFeatures.accepts(defrost, 0.5))
    }

    // --- валидация ---

    @Test
    fun validator_featureActionReasons() {
        fun errs(a: Action) = RuleValidator.validate(eventRule("r", listOf(a)))
        assertTrue(errs(Action.Feature("climate.temp", 22.0)).isEmpty())
        assertTrue(errs(Action.Feature("climate.temp", 22.3)).single().contains("недопустимо"))
        assertTrue(errs(Action.Feature("warp.drive", 1.0)).single().contains("неизвестная функция"))
        // Непроверенная функция валидна как правило: её блокирует исполнение, а не модель.
        assertTrue(errs(Action.Feature("seat.heat.fl", 2.0)).isEmpty())
    }

    @Test
    fun validator_appsListReasons() {
        fun errs(a: Action) = RuleValidator.validate(eventRule("r", listOf(a)))
        assertTrue(errs(Action.LaunchApp(listOf("ru.yandex.music", "ru.yandex.yandexnavi"))).isEmpty())
        assertTrue(errs(Action.LaunchApp(emptyList())).single().contains("выберите приложение"))
        assertTrue(errs(Action.LaunchApp(listOf("a.b", "a.b"))).single().contains("повтор"))
        assertTrue(errs(Action.LaunchApp(listOf("bad pkg"))).single().contains("пакет"))
        val many = (1..RuleValidator.MAX_APPS + 1).map { "app.p$it" }
        assertTrue(errs(Action.LaunchApp(many)).single().contains("больше"))
    }

    // --- сериализация ---

    @Test
    fun store_roundtripAppsAndFeatures() {
        val rules = listOf(
            eventRule("apps", listOf(Action.LaunchApp(listOf("ru.yandex.music", "ru.yandex.yandexnavi")))),
            eventRule("feat", listOf(Action.Feature("climate.temp", 22.5), Action.Feature("window.fl", 1.0)))
        )
        assertEquals(rules, RuleStore.decode(RuleStore.encode(rules)))
        assertTrue(RuleStore.encode(rules).contains("\"launchApps\""))
        assertTrue(RuleStore.encode(rules).contains("\"feature\""))
    }

    @Test
    fun store_readsLegacySinglePackage() {
        val json = """{"schemaVersion":1,"rules":[{"id":"old","triggers":[{"type":"event","kind":"READY"}],
            "actions":[{"type":"launchApp","pkg":"ru.yandex.music"}]}]}"""
        val rule = RuleStore.decode(json).single()
        assertEquals(Action.LaunchApp(listOf("ru.yandex.music")), rule.actions.single())
        assertEquals(listOf("ru.yandex.music"), (rule.actions.single() as Action.LaunchApp).packages)
    }

    @Test
    fun describe_showsAllPackagesAndFeatureValue() {
        assertEquals("LaunchApp(a.b+c.d)", Action.LaunchApp(listOf("a.b", "c.d")).describe())
        assertEquals("LaunchApp(a.b)", Action.LaunchApp("a.b").describe())
        assertEquals("Feature(seat.heat.fl=2.0)", Action.Feature("seat.heat.fl", 2.0).describe())
    }

    // --- исполнение через движок ---

    @Test
    fun engine_executesFeatureAction() {
        val executed = ArrayList<Action>()
        val sink = ActionSink { _, a -> executed += a; true }
        val e = engine(
            eventRule("heat", listOf(Action.Feature("seat.heat.fl", 3.0))),
            eventRule("apps", listOf(Action.LaunchApp(listOf("a.b", "c.d")))),
            sink = sink
        )
        val done = e.tick(0, emptyMap(), listOf(EngineEvent(SystemEvent.BOOT_READY)))
        assertEquals(
            listOf("heat: Feature(seat.heat.fl=3.0)", "apps: LaunchApp(a.b+c.d)"),
            done
        )
        assertEquals(
            listOf(Action.Feature("seat.heat.fl", 3.0), Action.LaunchApp(listOf("a.b", "c.d"))),
            executed
        )
    }
}
