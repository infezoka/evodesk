package com.evolute.fogbrake.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * «Не более N включений в минуту»: перегрузка окна — пауза и одна ошибка, а не
 * мгновенная «защита» (раньше повтор через debounce давал вторую ошибку за ~250 мс).
 */
class FogBrakeRateLimitTest {

    private class FakeActuator : FogLampActuator {
        override val id = "fake"
        override val isAvailable = true
        var lamp = false
        val sets = mutableListOf<Boolean>()

        override fun set(on: Boolean) {
            sets += on
            lamp = on
        }

        override fun ping() {}
    }

    private val act = FakeActuator()
    private val ctl = FogBrakeController(FogBrakeSettings(master = true, maxActivationsPerMin = 1), act)
    private var regen = true

    private fun sample(now: Long) = ctl.onSample(
        speedKmh = 50.0,
        powerKw = if (regen) -10.0 else 0.0, // ток ВВБ, А: × 355 В = -3.55 кВт
        currentA = 0.0,
        socPct = 50.0,
        brakePressed = false,
        pedalIsValid = true,
        lowBeamOn = true, // ближний горит — без принудительного света
        autoLightOn = false,
        autoLowBeamOn = null,
        fogLampOn = act.lamp,
        fogSwitchOn = false,
        nowMs = now,
        engineRpm = 0.0,
        voltageV = 355.0
    )

    private fun run(from: Long, to: Long) {
        var t = from
        while (t <= to) {
            sample(t)
            t += 100
        }
    }

    @Test
    fun oneOverload_countsOnce_thenResumesAfterWindow() {
        run(0, 300)
        assertEquals(FogState.ACTIVE, ctl.state) // первое включение окна (t=300)
        regen = false
        run(400, 900)
        assertEquals(FogState.ARMING, ctl.state)

        // Второй заход в ту же минуту — перегрузка окна: пауза и одна ошибка.
        regen = true
        run(1_000, 5_000)
        assertEquals(FogState.FAULT, ctl.state)
        assertEquals(1, ctl.faultCount)
        assertFalse(ctl.tripped)

        // Рекуперация то пропадает, то возвращается в той же минуте — счёт не растёт.
        regen = false
        run(5_100, 6_000)
        regen = true
        run(6_100, 30_000)
        assertEquals(1, ctl.faultCount)
        assertFalse(ctl.tripped)
        assertEquals(1, act.sets.count { it })

        // Окно освободилось (60 с от первого включения) — снова включаем.
        run(30_100, 61_000)
        assertEquals(FogState.ACTIVE, ctl.state)
        assertEquals(2, act.sets.count { it })
        assertFalse(ctl.tripped)
    }

    @Test
    fun secondOverloadInNewWindow_trips() {
        run(0, 300)
        regen = false
        run(400, 900)
        regen = true
        run(1_000, 2_000) // ошибка №1
        run(2_100, 61_000) // окно освободилось, включение в новом окне
        assertEquals(FogState.ACTIVE, ctl.state)
        regen = false
        run(61_100, 62_000)
        regen = true
        run(62_100, 63_000) // перегрузка нового окна — ошибка №2
        assertEquals(2, ctl.faultCount)
        assertTrue(ctl.tripped)
    }
}
