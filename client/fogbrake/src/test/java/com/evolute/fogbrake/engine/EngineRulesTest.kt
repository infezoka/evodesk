package com.evolute.fogbrake.engine

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineRulesTest {

    private val fog = "0x214002e1"

    // --- EVOCAR serve: события ---

    @Test
    fun beamModeEcho_isNotFogCommand() {
        // Возврат света в OFF (режим 1) раньше читался как «ПТФ ON» → last_command_on=true.
        assertEquals(
            BridgeEvent.OtherSet,
            BridgeEvent.parse("EVOCAR_SET id=0x214002df area=0 value=1", fog)
        )
        assertEquals(
            BridgeEvent.OtherSet,
            BridgeEvent.parse("EVOCAR_SET id=0x214002df area=0 value=2", fog)
        )
    }

    @Test
    fun fogEcho_onAndOff() {
        assertEquals(BridgeEvent.FogSet(true), BridgeEvent.parse("EVOCAR_SET id=0x214002e1 area=0 value=1", fog))
        assertEquals(BridgeEvent.FogSet(false), BridgeEvent.parse("EVOCAR_SET id=0x214002e1 area=0 value=2", fog))
        assertEquals(BridgeEvent.FogSet(true), BridgeEvent.parse("EVOCAR_SET id=0x214002E1 area=0 value=1", fog))
    }

    @Test
    fun failsafeVariants_areDistinct() {
        assertEquals(BridgeEvent.Failsafe, BridgeEvent.parse("EVOCAR_FAILSAFE", fog))
        assertEquals(BridgeEvent.FailsafeFail, BridgeEvent.parse("EVOCAR_FAILSAFE_FAIL boom", fog))
        // EVOCAR_FAILSAFE* — не ответ на get: не должен будить ожидающий query().
        assertEquals(BridgeEvent.Fail, BridgeEvent.parse("EVOCAR_FAIL usage", fog))
        assertEquals(BridgeEvent.Fail, BridgeEvent.parse("EVOCAR_FAIL", fog))
        assertEquals(BridgeEvent.Other, BridgeEvent.parse("EVOCAR_PONG", fog))
        assertEquals(BridgeEvent.Other, BridgeEvent.parse("EVOCAR_VALUE id=0x21400440 area=0 value=0", fog))
        assertEquals(BridgeEvent.Other, BridgeEvent.parse("EVOCAR_OFF_ON_EXIT", fog))
    }

    // --- Чья лампа после перезапуска ---

    @Test
    fun ownLamp_freshOnCommand() {
        assertTrue(ownLampAfterRestart(lastOn = true, lastAtWallMs = 1_000_000L, nowWallMs = 1_030_000L))
    }

    @Test
    fun ownLamp_offOrOldOrUnknown() {
        assertFalse(ownLampAfterRestart(lastOn = false, lastAtWallMs = 1_000_000L, nowWallMs = 1_001_000L))
        assertFalse(ownLampAfterRestart(lastOn = true, lastAtWallMs = 1_000_000L, nowWallMs = 1_060_000L))
        assertFalse(ownLampAfterRestart(lastOn = true, lastAtWallMs = 0L, nowWallMs = 10L))
        // Часы ушли назад (ГУ после ребута до синхронизации): раньше это давало «».
        assertFalse(ownLampAfterRestart(lastOn = true, lastAtWallMs = 1_700_000_000_000L, nowWallMs = 1_500_000_000_000L))
    }

    // --- Долг по свету на диске ---

    private fun snap(beam: Int?, trip: Boolean) = FogBrakeSnapshot(
        state = FogState.ARMING, reason = "", speedKmh = null, powerKw = null, currentA = null,
        motorPowerKw = null, generatorPowerKw = null, engineRpm = null, engineRunning = false,
        soc = null, brake = null, pedalValid = null, lowBeam = null, autoLight = null,
        autoLowBeam = null, fogLamp = null, fogSwitch = null, requestedOn = false,
        userOwned = false, blink = false, dataAgeMs = null, faultCount = 0, tripped = false,
        master = true, mode = FogMode.STEADY, beamRestoreMode = beam, tripActive = trip
    )

    @Test
    fun noController_neverErasesDebt() {
        // Поздний кадр старого моста / «Сбросить ошибку» без контроллера раньше писали 0/false.
        assertNull(beamDebtToPersist(null, persistedBeam = 3, persistedTrip = true))
    }

    @Test
    fun debtWrittenOnlyOnChange() {
        assertNull(beamDebtToPersist(snap(3, true), persistedBeam = 3, persistedTrip = true))
        assertEquals(3 to true, beamDebtToPersist(snap(3, true), persistedBeam = 0, persistedTrip = false))
        // Долг погашен контроллером — нули пишутся.
        assertEquals(0 to false, beamDebtToPersist(snap(null, false), persistedBeam = 3, persistedTrip = true))
    }

    // --- Cold-start watchdog ---

    @Test
    fun coldWatchdog_budgetSurvivesRestart() = runBlocking {
        var restarts = 0
        val jobs = mutableListOf<Job>()
        // Как в движке: перезапуск отменяет текущего сторожа и заводит нового с остатком.
        fun launchDog(left: Int) {
            jobs.lastOrNull()?.cancel()
            jobs += launch {
                coldStartWatchdog(left, 1L, { false }) { l ->
                    restarts++
                    launchDog(l)
                }
            }
        }
        launchDog(4)
        var i = 0
        while (i < jobs.size) {
            jobs[i].join()
            i++
        }
        assertEquals(4, restarts)
    }

    @Test
    fun coldWatchdog_stopsWhenBridgeHealthy() = runBlocking {
        var restarts = 0
        coldStartWatchdog(4, 1L, { true }) { restarts++ }
        assertEquals(0, restarts)
    }

    // --- Уведомление ---

    @Test
    fun notification_ignoresDetailChanges() = runBlocking {
        val a = FogBrakeStatus.of(snap(null, false).copy(reason = "Рекуперации нет: -1.0 А"))
        val b = FogBrakeStatus.of(snap(null, false).copy(reason = "Рекуперации нет: -1.1 А"))
        val c = FogBrakeStatus.of(snap(null, false).copy(state = FogState.ACTIVE, reason = "ПТФ горят"))
        assertFalse(a == b) // статус меняется с каждым кадром…
        val texts = notificationTexts(flowOf(a, b, a, c, c)) { false }.toList()
        // …а уведомление — только при смене строки.
        assertEquals(listOf("ПТФ-стоп: готов", "ПТФ-стоп: горят"), texts)
        assertEquals("Сон: ждёт включения зажигания", notificationText(true, a))
    }

    // --- Ползунок порога ---

    @Test
    fun slider_showsThresholdTheControllerUses() {
        val d = FogBrakeSettings()
        // Раньше показывали regenOnA × 0,36 = 1,8 кВт при фактическом пороге 1,5 кВт.
        assertEquals(d.regenOnKw, RegenSlider.shownKw(d), 1e-9)
        assertEquals(d.regenOnKw, RegenSlider.kwFor(RegenSlider.progressFor(d.regenOnKw)), 1e-9)
    }

    @Test
    fun slider_thresholdRoundTripAndHysteresis() {
        val s = RegenSlider.withThreshold(FogBrakeSettings(master = true), RegenSlider.kwFor(30)).validated()
        assertEquals(4.0, s.regenOnKw, 1e-9)
        assertTrue(s.regenOffKw < s.regenOnKw)
        assertTrue(s.regenOffA < s.regenOnA)
        val back = FogBrakeSettings.decode(FogBrakeSettings.encode(s))
        assertEquals(4.0, RegenSlider.shownKw(back), 1e-9)
        assertEquals(0, RegenSlider.progressFor(0.5))
        assertEquals(RegenSlider.MAX, RegenSlider.progressFor(500.0))
    }
}
