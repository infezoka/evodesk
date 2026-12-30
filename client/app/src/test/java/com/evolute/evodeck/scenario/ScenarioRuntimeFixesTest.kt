package com.evolute.evodeck.scenario

import com.evolute.evodeck.core.VehicleGateway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalTime

/**
 * Разбор жалобы «сценарии не работают» (2026-12-20, docs/SCENARIOS.md «Разбор 20.12»):
 * пресет отпирания на реальной последовательности поездки, мёртвый датчик массы сиденья,
 * молчаливая блокировка непроверенных команд, подъём потока машины рантаймом.
 */
class ScenarioRuntimeFixesTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val pack: ScenarioPresetPack by lazy {
        ScenarioPresets.parse(moduleFile("src/main/assets/scenario-presets.json").readText())
    }

    private fun preset(id: String): Rule = pack.byId(id)!!.rule.copy(enabled = true)

    /** Снимок как у VehicleGateway: скорость полем, селектор и замок — сырыми propId. */
    private fun snap(speed: Int, gear: Int, lock: Int, temp: Double = 15.0) =
        ScenarioRuntime.signalValues(
            VehicleGateway.State(
                speedKmh = speed,
                gearSelector = gear,
                raw = mapOf(
                    "0x214028c2" to speed.toDouble(),
                    "0x21400149" to gear.toDouble(),
                    "0x2140045a" to lock.toDouble(),
                    "0x216004b0" to temp,
                    "0x21400248" to 0.0
                )
            )
        )

    private class Recorder : ActionSink {
        val done = ArrayList<String>()
        override fun execute(ruleId: String, action: Action): Boolean {
            done += "$ruleId:${(action as? Action.Feature)?.feature ?: action}"
            return true
        }
    }

    private fun replay(rule: Rule, steps: List<Map<String, Double>>): List<String> {
        val sink = Recorder()
        val e = ScenarioEngine(sink)
        assertEquals(emptyMap<String, List<String>>(), e.setRules(listOf(rule)))
        steps.forEachIndexed { i, v -> e.tick(i * 1_000L, v, time = LocalTime.NOON) }
        return sink.done
    }

    /** Поездка 20.12 18:51: замок 2 (автозапирание с 20 км/ч), остановка, D → P. */
    @Test
    fun unlockParked_firesOnceOnRealTripSequence() {
        val steps = listOf(
            snap(20, 14, 2), snap(20, 14, 2), snap(5, 14, 2), snap(1, 14, 2),
            snap(0, 14, 2), snap(0, 14, 2), snap(0, 15, 2), snap(0, 15, 2), snap(0, 15, 2)
        )
        assertEquals(listOf("preset.unlock.parked:doors.unlock"), replay(preset("preset.unlock.parked"), steps))
    }

    /** 19:54:58: скорость 1→0 и селектор D→P в одном снимке. */
    @Test
    fun unlockParked_firesWhenStopAndParkCoincide() {
        val steps = listOf(snap(3, 14, 2), snap(3, 14, 2), snap(1, 14, 2), snap(0, 15, 2), snap(0, 15, 2))
        assertEquals(listOf("preset.unlock.parked:doors.unlock"), replay(preset("preset.unlock.parked"), steps))
    }

    @Test
    fun unlockParked_silentWhenAlreadyUnlocked() {
        val steps = listOf(snap(20, 14, 1), snap(1, 14, 1), snap(0, 14, 1), snap(0, 15, 1), snap(0, 15, 1))
        assertTrue(replay(preset("preset.unlock.parked"), steps).isEmpty())
    }

    /**
     * Датчик массы 0x21400248/49 во всех 26 поездках = 0 (проверено по CSV поездок 20.12):
     * пресеты сидений, завязанные на посадку, не срабатывали никогда.
     */
    @Test
    fun seatPresets_doNotDependOnDeadSeatMassSensor() {
        val mass = setOf("0x21400248", "0x21400249", "drSeatMass", "passSeatMass")
        pack.presets.forEach { p ->
            val used = p.rule.conditions.flatMap { it.signals() } + p.rule.triggers.mapNotNull { it.signalKey }
            assertTrue("${p.rule.id} использует массу сиденья", used.none { it in mass })
        }
    }

    @Test
    fun driverHeat_firesOnMinuteTickWhenCold() {
        val sink = Recorder()
        val e = ScenarioEngine(sink).also { it.setRules(listOf(preset("preset.seat.heat.driver"))) }
        e.tick(0, snap(0, 15, 1, temp = 15.0), time = LocalTime.NOON)
        e.tick(1_000, snap(0, 15, 1, temp = 15.0), listOf(EngineEvent(SystemEvent.TIME, "12:00")), LocalTime.NOON)
        assertEquals(
            listOf(
                "preset.seat.heat.driver:seat.heat.fl",
                "preset.seat.heat.driver:seat.vent.fl",
                "preset.seat.heat.driver:wheel.heat"
            ),
            sink.done
        )
    }

    @Test
    fun blockedFeatures_explainsSilentPresets() {
        val lock = preset("preset.lock.close")
        assertEquals(
            // С 1.80 окна убраны (машина закрывает их сама): люк «если открыт» и шторка.
            listOf("sunroof.close_if_open", "sunshade.close"),
            ScenarioSafety.blockedFeatures(lock, allowUnverified = false).map { it.id }
        )
        assertTrue(ScenarioSafety.blockedFeatures(lock, allowUnverified = true).isEmpty())
        assertEquals(
            listOf("doors.unlock"),
            ScenarioSafety.blockedFeatures(preset("preset.unlock.parked"), false).map { it.id }
        )
        // Передние сиденья проверены на машине — не блокируются.
        assertTrue(ScenarioSafety.blockedFeatures(preset("preset.seat.heat.driver"), false).isEmpty())
    }

    @Test
    fun feedKeeper_startsOnlyWithRulesAfterGraceAndUptime() {
        val k = FeedKeeper(graceMs = 30_000, retryMs = 60_000, minUptimeMs = 120_000)
        assertFalse("без правил не поднимаем", k.shouldStart(false, false, 200_000))
        assertFalse("поток запущен", k.shouldStart(true, true, 200_000))
        assertFalse("отсчёт начался", k.shouldStart(true, false, 200_000))
        assertFalse("< grace", k.shouldStart(true, false, 220_000))
        assertTrue(k.shouldStart(true, false, 230_000))
        assertFalse("повтор не чаще retry", k.shouldStart(true, false, 260_000))
        assertTrue(k.shouldStart(true, false, 290_000))
        val boot = FeedKeeper(graceMs = 0, minUptimeMs = 120_000)
        assertFalse("первые 2 мин после загрузки — нет", boot.shouldStart(true, false, 60_000))
        assertTrue(boot.shouldStart(true, false, 121_000))
    }

    /** Рантайм встаёт рядом с экраном: закрытие экрана поток не гасит; правил не стало — отпускает. */
    @Test
    fun feedKeeper_holdsNextToScreenAndReleases() {
        val k = FeedKeeper(graceMs = 30_000, retryMs = 60_000, minUptimeMs = 120_000)
        assertEquals("без правил не держим", FeedKeeper.Step.NONE, k.step(false, true, false, 5_000))
        assertEquals("поток уже идёт", FeedKeeper.Step.HOLD, k.step(true, true, false, 6_000))
        assertEquals("второй раз — нет", FeedKeeper.Step.NONE, k.step(true, true, true, 7_000))
        assertEquals("правила выключили", FeedKeeper.Step.RELEASE, k.step(false, true, true, 8_000))
        assertEquals("отсчёт", FeedKeeper.Step.NONE, k.step(true, false, false, 200_000))
        assertEquals(FeedKeeper.Step.START, k.step(true, false, false, 230_000))
        assertEquals("держим, но поток упал — тот же шаг", FeedKeeper.Step.START, k.step(true, false, true, 290_000))
    }

    @Test
    fun journalWorthy_errorsYesCooldownNo() {
        assertTrue(ScenarioTiming.isJournalWorthy("r: Feature(doors.unlock) не выполнено"))
        assertTrue(ScenarioTiming.isJournalWorthy("r: Feature(x) ошибка boom"))
        assertTrue(ScenarioTiming.isJournalWorthy("r: лимит 6/ч"))
        assertFalse(ScenarioTiming.isJournalWorthy("r: COOLDOWN"))
        assertFalse(ScenarioTiming.isJournalWorthy("r: само-запись сигнала, пропуск в cooldown"))
    }
}
