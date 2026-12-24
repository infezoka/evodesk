package com.evolute.evodeck.core.steering

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Обогрев руля: разбор статуса, команда, ступени и защита от лишних записей. */
class SteeringHeatTest {

    @Test
    fun decodeStatusLevelsAndOff() {
        assertEquals(0, SteeringHeat.decode(0.0))
        assertEquals(0, SteeringHeat.decode(4.0))
        assertEquals(1, SteeringHeat.decode(1.0))
        assertEquals(2, SteeringHeat.decode(2.0))
        assertEquals(3, SteeringHeat.decode(3.0))
        assertEquals(3, SteeringHeat.decode(3.2))
        assertNull(SteeringHeat.decode(null))
        assertNull(SteeringHeat.decode(Double.NaN))
        assertNull(SteeringHeat.decode(Double.POSITIVE_INFINITY))
        assertNull(SteeringHeat.decode(5.0))
        assertNull(SteeringHeat.decode(-1.0))
    }

    @Test
    fun commandUsesFourForOff() {
        assertEquals("s 0x214002c1 0 int 4", SteeringHeat.commandLine(0))
        assertEquals("s 0x214002c1 0 int 4", SteeringHeat.commandLine(-2))
        assertEquals("s 0x214002c1 0 int 1", SteeringHeat.commandLine(1))
        assertEquals("s 0x214002c1 0 int 2", SteeringHeat.commandLine(2))
        assertEquals("s 0x214002c1 0 int 3", SteeringHeat.commandLine(3))
        assertEquals("s 0x214002c1 0 int 3", SteeringHeat.commandLine(9))
        assertEquals(4, SteeringHeat.rawFor(0))
        assertEquals(2, SteeringHeat.rawFor(2))
    }

    @Test
    fun barTapSelectsLevelAndSecondTapTurnsOff() {
        // Из выключенного: тап по ступени включает её.
        assertEquals(2, SteeringHeat.barTarget(current = 0, known = true, tapped = 2))
        // Повторный тап по активной верхней ступени выключает.
        assertEquals(0, SteeringHeat.barTarget(current = 2, known = true, tapped = 2))
        // Тап по другой ступени переключает.
        assertEquals(3, SteeringHeat.barTarget(current = 2, known = true, tapped = 3))
        assertEquals(1, SteeringHeat.barTarget(current = 3, known = true, tapped = 1))
        // Неизвестный уровень: первая запись уходит всегда (даже «0» → выбранная).
        assertEquals(1, SteeringHeat.barTarget(current = 0, known = false, tapped = 1))
        // Выход за диапазон зажимается в 1..3.
        assertEquals(3, SteeringHeat.barTarget(current = 0, known = true, tapped = 99))
        assertEquals(1, SteeringHeat.barTarget(current = 0, known = true, tapped = -5))
    }

    @Test
    fun shouldSendSkipsOnlyWhenKnownAndSame() {
        assertTrue(SteeringHeat.shouldSend(1, 0, known = true))
        assertTrue(SteeringHeat.shouldSend(0, 1, known = true))
        assertFalse(SteeringHeat.shouldSend(2, 2, known = true))
        // Неизвестное состояние: шлём даже «то же» значение, чтобы синхронизировать.
        assertTrue(SteeringHeat.shouldSend(0, 0, known = false))
        assertTrue(SteeringHeat.shouldSend(2, 2, known = false))
    }

    @Test
    fun labelsAndSemantics() {
        assertEquals("?", SteeringHeat.label(0, known = false))
        assertEquals("выкл", SteeringHeat.label(0, known = true))
        assertEquals("выкл", SteeringHeat.label(4, known = true))
        assertEquals("2", SteeringHeat.label(2, known = true))
        assertEquals("выкл", SteeringHeat.label(99, known = true))
        assertEquals("состояние неизвестно", SteeringHeat.stateDescription(0, known = false))
        assertEquals("выключен", SteeringHeat.stateDescription(0, known = true))
        assertEquals("ступень 2 из 3", SteeringHeat.stateDescription(2, known = true))
    }

    @Test
    fun freshWindowAndHoldWindow() {
        assertTrue(SteeringHeatRuntime.fresh(1000L, 2500L))
        assertFalse(SteeringHeatRuntime.fresh(1000L, 5000L))
        assertFalse(SteeringHeatRuntime.fresh(null, 1000L))
        assertFalse(SteeringHeatRuntime.fresh(2000L, 1000L))
    }

    @Test
    fun runtimeSyncAndOptimisticRollback() {
        SteeringHeatRuntime.reset()
        assertEquals(SteeringHeatState(0, false), SteeringHeatRuntime.state.value)
        // Без свежести/без ключа состояние не меняется.
        SteeringHeatRuntime.onVehicle(
            com.evolute.evodeck.core.VehicleGateway.State(
                raw = mapOf("0x21400423" to 2.0),
                receivedAtMs = null
            )
        )
        assertEquals(SteeringHeatState(0, false), SteeringHeatRuntime.state.value)
        // Локальная запись выставляет оптимистичное состояние и откатывается.
        val before = SteeringHeatState(0, true)
        SteeringHeatRuntime.set(before)
        SteeringHeatRuntime.hold(true)
        SteeringHeatRuntime.set(SteeringHeatState(3, true))
        SteeringHeatRuntime.set(before)
        SteeringHeatRuntime.hold(false)
        assertEquals(before, SteeringHeatRuntime.state.value)
        SteeringHeatRuntime.reset()
    }
}
