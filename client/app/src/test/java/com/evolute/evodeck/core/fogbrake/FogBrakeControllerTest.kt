package com.evolute.evodeck.core.fogbrake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FogBrakeControllerTest {

    private class FakeActuator : FogLampActuator {
        override val id = "fake"
        override var isAvailable = true
        val calls = mutableListOf<Boolean>()
        var pings = 0
        override fun set(on: Boolean) {
            calls.add(on)
        }
        override fun ping() {
            pings++
        }
    }

    private fun settings(
        mode: FogMode = FogMode.STEADY,
        debounce: Long = 100,
        blinkOn: Long = 200,
        blinkOff: Long = 200,
        maxOn: Long = 30_000,
        maxSoc: Double = 95.0
    ) = FogBrakeSettings(
        master = true,
        mode = mode,
        debounceOnMs = debounce,
        blinkOnMs = blinkOn,
        blinkOffMs = blinkOff,
        maxOnMs = maxOn,
        maxSocPct = maxSoc,
        staleMs = 600,
        minOffMs = 200
    )

    private fun feed(
        c: FogBrakeController,
        t: Long,
        speed: Double? = 50.0,
        power: Double? = -5.0,
        current: Double? = -5.0,
        soc: Double? = 50.0,
        brake: Boolean? = false,
        pedalValid: Boolean? = true,
        fog: Boolean? = false,
        sw: Boolean? = false,
        lowBeam: Boolean? = true,
        autoLight: Boolean? = false,
        engineRpm: Double? = 0.0,
        drive: Double? = null
    ) = c.onSample(
        speed, power, current, soc, brake, pedalValid, lowBeam, autoLight, fog, sw,
        t, engineRpm, 355.0, drive
    )

    @Test
    fun activatesOnRegenAndTurnsOffWhenRegenEnds() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0)
        feed(c, 50)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        assertTrue(a.calls.contains(true))

        feed(c, 400)
        assertEquals(FogState.ACTIVE, c.state)

        // minOnMs держит лампу чуть дольше окончания рекуперации.
        feed(c, 450, power = -0.1, current = -0.1)
        assertEquals(FogState.ACTIVE, c.state)
        feed(c, 650, power = -0.1, current = -0.1)
        assertEquals(FogState.ARMING, c.state)
        assertEquals(false, a.calls.last())
    }

    @Test
    fun doesNotActivateWhenBrakePedalPressed() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, brake = true)
        feed(c, 500, brake = true)
        assertEquals(FogState.ARMING, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun doesNotActivateWhenPedalInvalid() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, pedalValid = false)
        feed(c, 500, pedalValid = false)
        assertEquals(FogState.ARMING, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun doesNotActivateAtHighSoc() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(maxSoc = 95.0), a)
        feed(c, 0, soc = 96.0)
        feed(c, 500, soc = 96.0)
        assertEquals(FogState.ARMING, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun doesNotActivateWithoutRegen() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, power = 0.5, current = 0.5)
        feed(c, 500, power = 0.5, current = 0.5)
        assertEquals(FogState.ARMING, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun doesNotActivateWithoutLowBeam() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, lowBeam = false)
        feed(c, 500, lowBeam = false)
        assertEquals(FogState.ARMING, c.state)
        assertTrue(a.calls.isEmpty())
        assertTrue(c.snapshot().reason.contains("ближний свет"))
    }

    @Test
    fun activatesInAutoModeWithoutLowBeam() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, lowBeam = false, autoLight = true)
        feed(c, 200, lowBeam = false, autoLight = true)
        feed(c, 500, lowBeam = false, autoLight = true)
        assertEquals(FogState.ACTIVE, c.state)
        assertTrue(a.calls.contains(true))
    }

    @Test
    fun respectsLampAlreadyOnAtStart() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a, weOwnLamp = false)
        feed(c, 0, fog = true)
        feed(c, 500, fog = true)
        assertEquals(FogState.USER_OWNED, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun turnsOffOwnLampLeftFromPreviousRun() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a, weOwnLamp = true)
        feed(c, 0, fog = true)
        assertEquals(FogState.ARMING, c.state)
        assertEquals(listOf(false), a.calls)
    }

    @Test
    fun userTurnsLampOnWhileArming() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, fog = false)
        feed(c, 500, fog = true)
        assertEquals(FogState.USER_OWNED, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun userTurnsLampOffWhileActive() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        // Человек выключил лампу: она не горит дольше writeGraceMs + manualConfirmMs.
        feed(c, 5_000, fog = false)
        feed(c, 8_000, fog = false)
        assertEquals(FogState.USER_OWNED, c.state)
        // Мы не отправляем OFF: лампа уже выключена человеком, автоматика не вмешивается.
        assertEquals(listOf(true), a.calls)
    }

    @Test
    fun blinkModeDetectsManualLampOn() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(mode = FogMode.BLINK, blinkOn = 200, blinkOff = 200), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        // Человек включает ПТФ и держит их включёнными во время моргания.
        var t = 250L
        while (t <= 2_500L) {
            feed(c, t, fog = true)
            c.onTick(t + 50)
            t += 100
        }
        assertEquals(FogState.USER_OWNED, c.state)
    }

    @Test
    fun generatorChargingDoesNotLookLikeRegen() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        // ДВС работает, ток неизвестен, но мощность отрицательная (зарядка генератором).
        feed(c, 0, power = -5.0, current = null, engineRpm = 1_200.0)
        feed(c, 500, power = -5.0, current = null, engineRpm = 1_200.0)
        assertEquals(FogState.ARMING, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun powerFallbackWorksWhenEngineOff() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, power = -5.0, current = null, engineRpm = 0.0)
        feed(c, 500, power = -5.0, current = null, engineRpm = 0.0)
        assertEquals(FogState.ACTIVE, c.state)
        assertTrue(a.calls.contains(true))
    }

    @Test
    fun engineRunning_usesDrivePowerNotGridCurrent() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        // ДВС работает, ток зарядки от сети 0, ВВБ отрицательна от генератора,
        // но привод отдаёт -8 кВт (рекуперация) — ПТФ должны включиться.
        feed(c, 0, power = -30.0, current = 0.0, engineRpm = 1_500.0, drive = -8.0)
        feed(c, 300, power = -30.0, current = 0.0, engineRpm = 1_500.0, drive = -8.0)
        assertEquals(FogState.ACTIVE, c.state)
        assertTrue(a.calls.contains(true))
    }

    @Test
    fun engineRunning_generatorChargingAtCruiseDoesNotActivate() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, power = -30.0, current = 0.0, engineRpm = 1_500.0, drive = 0.0)
        feed(c, 300, power = -30.0, current = 0.0, engineRpm = 1_500.0, drive = 0.0)
        feed(c, 600, power = -30.0, current = 0.0, engineRpm = 1_500.0, drive = 0.0)
        assertEquals(FogState.ARMING, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun engineRunning_regenByBatteryChargingAndDecel() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        // ДВС работает, 0x21600142 = 0 (на F515 не уходит в минус), ВВБ заряжается (-14.5 А),
        // машина замедляется — это рекуперация, ПТФ должны включиться (поездка 20.12.2026).
        feed(c, 0, speed = 60.0, power = -14.5, current = 0.0, engineRpm = 1_500.0, drive = 0.0)
        feed(c, 900, speed = 58.0, power = -14.5, current = 0.0, engineRpm = 1_500.0, drive = 0.0)
        feed(c, 1_100, speed = 57.0, power = -14.5, current = 0.0, engineRpm = 1_500.0, drive = 0.0)
        assertEquals(FogState.ACTIVE, c.state)
        assertTrue(a.calls.contains(true))
    }

    @Test
    fun unknownRpm_usesDrivePower() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, power = -30.0, current = 0.0, engineRpm = null, drive = -8.0)
        feed(c, 300, power = -30.0, current = 0.0, engineRpm = null, drive = -8.0)
        assertEquals(FogState.ACTIVE, c.state)
    }

    @Test
    fun unknownRpm_withoutDrivePower_fallsBackToDeceleration() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, speed = 60.0, power = -5.0, current = 0.0, engineRpm = null, drive = null)
        feed(c, 900, speed = 58.0, power = -5.0, current = 0.0, engineRpm = null, drive = null)
        feed(c, 1100, speed = 57.0, power = -5.0, current = 0.0, engineRpm = null, drive = null)
        assertEquals(FogState.ACTIVE, c.state)

        val a2 = FakeActuator()
        val c2 = FogBrakeController(settings(), a2)
        feed(c2, 0, speed = 60.0, power = -5.0, current = 0.0, engineRpm = null, drive = null)
        feed(c2, 900, speed = 60.0, power = -5.0, current = 0.0, engineRpm = null, drive = null)
        feed(c2, 1100, speed = 60.0, power = -5.0, current = 0.0, engineRpm = null, drive = null)
        assertEquals(FogState.ARMING, c2.state)
    }

    @Test
    fun missingSpeedWhileActiveTurnsLampOff() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        // Кадр без скорости (например, ошибка сигнала) не должен оставлять ПТФ гореть.
        feed(c, 300, speed = null)
        assertEquals(FogState.ARMING, c.state)
        assertEquals(false, a.calls.last())
    }

    @Test
    fun staleReadbackAfterOurOffIsNotManual() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)

        // Рекуперация закончилась — после minOnMs мы отправили OFF.
        feed(c, 650, power = -0.1, current = -0.1)
        assertEquals(FogState.ARMING, c.state)

        // BCM ещё отдаёт старое «горит»: это не ручное включение.
        feed(c, 700, fog = true, power = -0.1, current = -0.1)
        feed(c, 1_400, fog = true, power = -0.1, current = -0.1)
        assertEquals(FogState.ARMING, c.state)

        // Readback догнал команду.
        feed(c, 2_700, fog = false, power = -0.1, current = -0.1)
        assertEquals(FogState.ARMING, c.state)

        // А вот устойчивое «горит» без рекуперации — уже ручной режим.
        feed(c, 5_200, fog = true, power = 0.0, current = 0.0)
        feed(c, 8_200, fog = true, power = 0.0, current = 0.0)
        assertEquals(FogState.USER_OWNED, c.state)
    }

    @Test
    fun staleDataTurnsOff() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        c.onTick(1_000)
        assertEquals(FogState.ARMING, c.state)
        assertEquals(false, a.calls.last())
    }

    @Test
    fun maxOnTimeTurnsOffAndWaitsForRegenDrop() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(maxOn = 5_000), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        feed(c, 5_300)
        assertEquals(FogState.ARMING, c.state)
        assertEquals(false, a.calls.last())
        // Пока рекуперация не спала — не включаем снова.
        feed(c, 5_500)
        assertEquals(FogState.ARMING, c.state)
        feed(c, 5_700, power = 0.0, current = 0.0)
        feed(c, 5_900, power = -5.0, current = -5.0)
        feed(c, 6_200, power = -5.0, current = -5.0)
        assertEquals(FogState.ACTIVE, c.state)
    }

    @Test
    fun blinkModeToggles() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(mode = FogMode.BLINK, blinkOn = 200, blinkOff = 200), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        assertTrue(a.calls.contains(true))

        c.onTick(450)
        assertTrue(a.calls.contains(false))
        c.onTick(650)
        assertEquals(true, a.calls.last())
    }

    @Test
    fun blinkModeDoesNotTouchUserLamp() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(mode = FogMode.BLINK), a)
        feed(c, 0, fog = true)
        c.onTick(500)
        assertEquals(FogState.USER_OWNED, c.state)
        assertTrue(a.calls.isEmpty())
    }

    @Test
    fun switchPulseDoesNotStopAutomation() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, sw = false)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        // BCM_FOGLIGHTSWITCHSTATUS может пульсировать вместе с лампой;
        // это не должно трактоваться как ручное включение.
        feed(c, 400, sw = true)
        assertEquals(FogState.ACTIVE, c.state)
    }

    @Test
    fun resumesAfterManualOffAndCooldown() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0)
        feed(c, 200)
        assertEquals(FogState.ACTIVE, c.state)
        // Человек выключил лампу: пауза 60 с.
        feed(c, 5_000, fog = false)
        feed(c, 8_000, fog = false)
        assertEquals(FogState.USER_OWNED, c.state)
        // После паузы и при продолжающейся рекуперации автоматика снова включается.
        feed(c, 70_000, fog = false)
        feed(c, 70_500, fog = false)
        assertEquals(FogState.ACTIVE, c.state)
        assertTrue(a.calls.contains(true))
    }

    @Test
    fun singleFaultClearsWithFreshDataWhileBridgeIsUp() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, power = 0.0, current = 0.0)
        // Watchdog сработал, мост на связи: сбой засчитан, но защита (2 сбоя) не сработала.
        c.faultFromBridge(100, "Watchdog выключил ПТФ")
        assertEquals(FogState.FAULT, c.state)
        feed(c, 200, power = 0.0, current = 0.0)
        assertEquals("статус «нет связи» не должен висеть", FogState.ARMING, c.state)
        assertEquals(1, c.faultCount)
        assertFalse(c.tripped)
        // Автоматика снова работает как обычно.
        feed(c, 300)
        feed(c, 450)
        assertEquals(FogState.ACTIVE, c.state)
    }

    @Test
    fun bridgeDropoutIsFaultUntilBridgeReturns() {
        val a = FakeActuator()
        val c = FogBrakeController(settings(), a)
        feed(c, 0, power = 0.0, current = 0.0)
        a.isAvailable = false
        feed(c, 100, power = 0.0, current = 0.0)
        assertEquals(FogState.FAULT, c.state)
        feed(c, 200, power = 0.0, current = 0.0)
        assertEquals(FogState.FAULT, c.state)
        a.isAvailable = true
        feed(c, 300, power = 0.0, current = 0.0)
        assertEquals(FogState.ARMING, c.state)
        assertEquals("пропажа моста не засчитывается", 0, c.faultCount)
    }

    /**
     * После ребута мост (ADB/serve в Enforcing) поднимается не с первой попытки:
     * FogBrakeRuntime повторяет запуск и сообщает о неудачах без счёта. Раньше неготовый
     * мост засчитывался — две неудачи взводили защиту, и ПТФ не работали до ручного сброса.
     */
    @Test
    fun repeatedBridgeStartFailuresDoNotTripAndRegenWorksAfterReconnect() {
        val a = FakeActuator()
        a.isAvailable = false
        val c = FogBrakeController(settings(), a)
        var t = 0L
        repeat(10) {
            c.faultFromBridge(t, "EvoCar serve завершился", counted = false)
            c.faultFromBridge(t, "Мост к CarService недоступен", counted = false)
            feed(c, t, power = 0.0, current = 0.0)
            t += 100
        }
        assertEquals(FogState.FAULT, c.state)
        assertFalse(c.tripped)
        assertEquals(0, c.faultCount)
        assertTrue("без моста команд нет", a.calls.isEmpty())
        a.isAvailable = true
        feed(c, t, power = 0.0, current = 0.0)
        assertEquals(FogState.ARMING, c.state)
        // Рекуперация в EV: −40 А × 355 В ≈ −14 кВт.
        feed(c, t + 100, power = -40.0, current = -40.0)
        feed(c, t + 250, power = -40.0, current = -40.0)
        assertEquals(FogState.ACTIVE, c.state)
        assertEquals(listOf(true), a.calls)
    }

    /** Право на команду пропало между проверкой и включением: лампа не наша, и чужую потом не гасим. */
    @Test
    fun refusedCommandIsNotSentAndLampIsNotOurs() {
        var no: String? = "другая прошивка"
        val calls = mutableListOf<Boolean>()
        val a = object : FogLampActuator {
            override val id = "gated"
            override val isAvailable = true
            override fun refusal() = no
            override fun set(on: Boolean) { calls += on }
            override fun ping() = Unit
        }
        for (mode in FogMode.values()) {
            no = "другая прошивка"
            calls.clear()
            val c = FogBrakeController(settings(mode), a)
            var t = 0L
            repeat(60) { feed(c, t); t += 100 }
            assertTrue("команд нет: $calls", calls.isEmpty())
            assertFalse("отказ — не частые включения", c.tripped)
            assertEquals(0, c.faultCount)
            assertFalse(c.snapshot().requestedOn)
            // Человек включил ПТФ сам: автоматика их не гасит.
            feed(c, t, fog = true); feed(c, t + 100, fog = true)
            c.kill(t + 200, "выключили")
            assertTrue(calls.isEmpty())
            // Команду открыли — работает как обычно.
            no = null
            val c2 = FogBrakeController(settings(mode), a)
            feed(c2, 0); feed(c2, 50); feed(c2, 200)
            assertEquals(listOf(true), calls)
        }
    }

    /** Причина от моста не чередуется с общей «мост недоступен»: в журнале одна строка, а не две на каждую попытку. */
    @Test
    fun bridgeReasonIsShownAndLoggedOnce() {
        val a = object : FogLampActuator {
            override val id = "down"
            override val isAvailable = false
            override val whyUnavailable = "ADB: Connection refused"
            override fun set(on: Boolean) = error("команд быть не должно")
            override fun ping() = Unit
        }
        val log = mutableListOf<String>()
        val c = FogBrakeController(settings(), a, { log += it })
        repeat(20) { feed(c, it * 100L); c.faultFromBridge(it * 100L + 50, "ADB: Connection refused", counted = false) }
        assertEquals("ADB: Connection refused", c.snapshot().reason)
        assertFalse(c.snapshot().linked)
        assertEquals(1, log.count { it.startsWith("fault") })
    }
}
