package com.evolute.fogbrake.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Принудительный ближний свет на время поездки: включение, подтверждение,
 * возврат прежнего режима света. Время передаётся вручную, без реальных таймеров.
 */
class FogBrakeTripBeamTest {

    /** Фейковый актуатор: пишет все вызовы в [calls] и эмулирует readback лампы ПТФ. */
    private class FakeActuator : FogLampActuator {
        override val id = "fake"
        var available = true
        override val isAvailable: Boolean get() = available
        val calls = mutableListOf<String>()
        var lamp = false

        override fun set(on: Boolean) {
            calls += "set:$on"
            lamp = on
        }

        override fun ping() {}

        override fun beamMode(mode: Int) {
            calls += "beam:$mode"
        }

        fun beamCalls(): List<String> = calls.filter { it.startsWith("beam:") }
    }

    private lateinit var act: FakeActuator
    private lateinit var ctl: FogBrakeController
    private val settings = FogBrakeSettings(master = true)

    // Текущее «состояние автомобиля», которое подаётся в onSample.
    private var speed = 50.0
    private var current = -20.0 // рекуперация: ток ВВБ отрицательный
    private var lowBeam = false
    private var autoLight = true
    private var engineRpm = 0.0
    private var driveKw: Double? = null
    private var powerOverride: Double? = null

    @Before
    fun setUp() {
        act = FakeActuator()
        ctl = FogBrakeController(settings, act)
    }

    private fun sample(now: Long, c: FogBrakeController = ctl) {
        val power = powerOverride ?: if (current < 0) -10.0 else 0.0
        c.onSample(
            speedKmh = speed,
            powerKw = power,
            currentA = current,
            socPct = 50.0,
            brakePressed = false,
            pedalIsValid = true,
            lowBeamOn = lowBeam,
            autoLightOn = autoLight,
            autoLowBeamOn = null,
            fogLampOn = act.lamp,
            fogSwitchOn = false,
            nowMs = now,
            engineRpm = engineRpm,
            voltageV = 355.0,
            driveKw = driveKw
        )
    }

    /** Кадры каждые [step] мс от [from] до [to] включительно (данные остаются свежими). */
    private fun run(from: Long, to: Long, step: Long = 100) {
        var t = from
        while (t <= to) {
            sample(t)
            t += step
        }
    }

    /**
     * Стартует поездку: кадры 0..300 мс (debounce 250 мс → первая активация на 300 мс).
     * Если ближний был выключен — на 400 мс «BCM зажигает фары», ПТФ включаются.
     */
    private fun startConfirmedTrip(auto: Boolean) {
        lowBeam = false
        autoLight = auto
        run(0, 300)
        lowBeam = true
        sample(400)
    }

    private fun goIdle() {
        speed = 0.0
        current = 0.0
    }

    // 1
    @Test
    fun lowBeamAlreadyOn_noBeamCommand_noRestore_tripActive() {
        lowBeam = true
        autoLight = true
        run(0, 300)
        val snap = ctl.snapshot()
        assertTrue(act.beamCalls().isEmpty())
        assertNull(snap.beamRestoreMode)
        assertTrue(snap.tripActive)
        // Фары горят — ПТФ включаются сразу, без ожидания подтверждения.
        assertEquals(listOf("set:true"), act.calls)
    }

    // 2
    @Test
    fun dayAuto_forcesLowBeam_restoreAuto_fogWaitsForConfirmation() {
        lowBeam = false
        autoLight = true
        run(0, 200)
        assertTrue(act.calls.isEmpty()) // debounce ещё идёт
        sample(300)
        assertEquals(listOf("beam:${FogBrakeController.BEAM_MODE_LOW}"), act.calls)
        val snap = ctl.snapshot()
        assertEquals(FogBrakeController.BEAM_MODE_AUTO, snap.beamRestoreMode)
        assertTrue(snap.tripActive)
        // Пока ближний не подтверждён, лампа не включается (но и таймаут ещё не вышел).
        run(400, 1700)
        assertEquals(listOf("beam:2"), act.calls)
    }

    // 3
    @Test
    fun lightOff_restoreModeIsOff() {
        lowBeam = false
        autoLight = false
        run(0, 300)
        assertEquals(listOf("beam:2"), act.calls)
        assertEquals(FogBrakeController.BEAM_MODE_OFF, ctl.snapshot().beamRestoreMode)
    }

    // 4
    @Test
    fun beamConfirmed_startsFogEpisode() {
        lowBeam = false
        autoLight = true
        run(0, 300)
        assertFalse(act.lamp)
        // Ближний загорелся в пределах BEAM_CONFIRM_MS.
        lowBeam = true
        sample(400)
        assertEquals(listOf("beam:2", "set:true"), act.calls)
        assertEquals(FogState.ACTIVE, ctl.snapshot().state)
        // Подтверждённый ближний не откатывается: restore-долг остаётся до конца поездки.
        assertEquals(FogBrakeController.BEAM_MODE_AUTO, ctl.snapshot().beamRestoreMode)
    }

    // 5
    @Test
    fun noConfirmation_restoresPreviousMode_andFogNeverTurnsOnThisTrip() {
        lowBeam = false
        autoLight = true
        run(0, 300) // запрос ближнего на 300 мс
        run(400, 1700)
        assertEquals(listOf("beam:2"), act.calls) // таймаут (300 + 1500) ещё не наступил
        sample(300 + FogBrakeController.BEAM_CONFIRM_MS)
        assertEquals(listOf("beam:2", "beam:3"), act.calls)
        assertNull(ctl.snapshot().beamRestoreMode)
        // Рекуперация продолжается (в т.ч. новые «заходы» с паузами) — лампа не включается.
        run(1900, 6000)
        current = 0.0
        run(6100, 6500)
        current = -20.0
        run(6600, 9000)
        assertFalse(act.calls.contains("set:true"))
        assertEquals(listOf("beam:2", "beam:3"), act.calls)
        assertTrue(ctl.snapshot().tripActive)
    }

    // 6
    @Test
    fun tripEndsAfterIdle_fogOff_thenBeamRestored() {
        startConfirmedTrip(auto = true)
        assertEquals(listOf("beam:2", "set:true"), act.calls)
        goIdle()
        // Стоянка отсчитывается от первого кадра со скоростью 0 (500 мс).
        run(500, 500 + settings.tripEndIdleMs - 100)
        assertTrue(ctl.snapshot().tripActive)
        assertEquals(listOf("beam:2"), act.beamCalls())
        sample(500 + settings.tripEndIdleMs)
        val snap = ctl.snapshot()
        assertFalse(snap.tripActive)
        assertNull(snap.beamRestoreMode)
        // Порядок: ПТФ OFF, затем возврат режима света.
        assertEquals(listOf("beam:2", "set:true", "set:false", "beam:3"), act.calls)
    }

    // 7
    @Test
    fun kill_restoresBeamMode_andEndsTrip() {
        startConfirmedTrip(auto = true)
        ctl.kill(500, "stop")
        assertEquals(listOf("beam:2", "set:true", "set:false", "beam:3"), act.calls)
        val snap = ctl.snapshot()
        assertFalse(snap.tripActive)
        assertNull(snap.beamRestoreMode)
        assertEquals(FogState.OFF, snap.state)
    }

    // 7b: перезапуск на лету (keepTrip) свет не трогает
    @Test
    fun killKeepTrip_doesNotTouchBeamMode() {
        startConfirmedTrip(auto = true)
        ctl.kill(500, "restart", keepTrip = true)
        assertEquals(listOf("beam:2"), act.beamCalls())
        val snap = ctl.snapshot()
        assertTrue(snap.tripActive)
        assertEquals(FogBrakeController.BEAM_MODE_AUTO, snap.beamRestoreMode)
    }

    // 8
    @Test
    fun driverSwitchesLightOff_noRestoreEver_tripStaysActiveUntilIdle() {
        startConfirmedTrip(auto = true)
        // Водитель выключил свет (и фары, и AUTO).
        lowBeam = false
        autoLight = false
        run(500, 500 + FogBrakeController.BEAM_DRIVER_OFF_MS - 100)
        // Ещё не прошло BEAM_DRIVER_OFF_MS — долг не снят.
        assertEquals(FogBrakeController.BEAM_MODE_AUTO, ctl.snapshot().beamRestoreMode)
        sample(500 + FogBrakeController.BEAM_DRIVER_OFF_MS)
        var snap = ctl.snapshot()
        assertNull(snap.beamRestoreMode)
        assertTrue(snap.tripActive)
        assertFalse(act.lamp)
        // Рекуперация продолжается — ни ближний, ни ПТФ повторно не включаются.
        run(3000, 10_000)
        assertEquals(listOf("beam:2"), act.beamCalls())
        assertEquals(1, act.calls.count { it == "set:true" })
        assertFalse(act.lamp)
        snap = ctl.snapshot()
        assertTrue(snap.tripActive)
        // Конец поездки по стоянке: возврата света нет.
        goIdle()
        run(10_100, 10_100 + settings.tripEndIdleMs)
        assertFalse(ctl.snapshot().tripActive)
        assertEquals(listOf("beam:2"), act.beamCalls())
    }

    // 9
    @Test
    fun restoreHappensOnlyOnce() {
        startConfirmedTrip(auto = true)
        goIdle()
        val end = 500 + settings.tripEndIdleMs
        run(500, end)
        assertEquals(1, act.calls.count { it == "beam:3" })
        val before = act.calls.toList()
        // Дальше тики и кадры стоянки не должны повторять команду.
        var t = end + 100
        repeat(50) {
            ctl.onTick(t)
            t += 100
        }
        run(t, t + 5_000)
        assertEquals(before, act.calls)
        assertEquals(1, act.calls.count { it == "beam:3" })
    }

    // 10
    @Test
    fun bridgeUnavailable_restoreIsKept_andDoneAfterBridgeReturns() {
        startConfirmedTrip(auto = true)
        act.available = false
        sample(500)
        sample(600)
        ctl.onTick(700)
        var snap = ctl.snapshot()
        // Вернуть свет нечем — долг остаётся в снапшоте (его увидит и следующий запуск).
        assertEquals(FogBrakeController.BEAM_MODE_AUTO, snap.beamRestoreMode)
        assertFalse(snap.tripActive)
        assertTrue(act.calls.none { it == "beam:3" })
        // Мост вернулся: свежий кадр лампы → OFF для ПТФ и возврат режима света.
        act.available = true
        sample(800)
        snap = ctl.snapshot()
        assertNull(snap.beamRestoreMode)
        assertEquals(1, act.calls.count { it == "beam:3" })
        assertEquals("beam:3", act.calls.last())
        // Повторно не отправляется.
        ctl.onTick(900)
        ctl.onTick(1000)
        assertEquals(1, act.calls.count { it == "beam:3" })
    }

    // Доп.: долг по свету от прошлого запуска возвращается новым контроллером
    @Test
    fun resumedBeamDebt_isRestoredByNewController() {
        val fresh = FogBrakeController(settings, act, resumeBeamMode = FogBrakeController.BEAM_MODE_AUTO)
        assertEquals(FogBrakeController.BEAM_MODE_AUTO, fresh.snapshot().beamRestoreMode)
        lowBeam = false
        current = 0.0
        sample(0, fresh)
        assertEquals(listOf("beam:3"), act.calls)
        assertNull(fresh.snapshot().beamRestoreMode)
        sample(100, fresh)
        assertEquals(listOf("beam:3"), act.calls)
    }

    // Доп.: чистая функция выбора режима
    @Test
    fun restoreBeamMode_mapping() {
        assertNull(FogBrakeController.restoreBeamMode(autoLight = true, lowBeam = true))
        assertNull(FogBrakeController.restoreBeamMode(autoLight = false, lowBeam = true))
        assertEquals(3, FogBrakeController.restoreBeamMode(autoLight = true, lowBeam = false))
        assertEquals(1, FogBrakeController.restoreBeamMode(autoLight = false, lowBeam = false))
        assertEquals(1, FogBrakeController.restoreBeamMode(autoLight = null, lowBeam = null))
    }

    @Test
    fun engineRunning_usesDrivePower() {
        lowBeam = true
        autoLight = false
        engineRpm = 1_500.0
        current = 0.0
        powerOverride = -30.0
        driveKw = -8.0
        run(0, 400)
        assertEquals(FogState.ACTIVE, ctl.snapshot().state)
        assertTrue(act.lamp)
    }

    @Test
    fun engineRunning_generatorChargingAtCruiseDoesNotActivate() {
        lowBeam = true
        autoLight = false
        engineRpm = 1_500.0
        current = 0.0
        powerOverride = -30.0
        driveKw = 0.0
        run(0, 800)
        assertEquals(FogState.ARMING, ctl.snapshot().state)
        assertFalse(act.lamp)
    }
}
