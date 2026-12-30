package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.VehicleGateway
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrakeLampTest {

    @Test
    fun parsesBrakeFromWatchLine() {
        val on = VehicleGateway.parseLine("EVOCAR_T t=1700000000000 0x214028c2=42 0x21400143=1")
        assertEquals(true, on.brake)
        assertEquals(42, on.speedKmh)
        val off = VehicleGateway.parseLine("EVOCAR_T t=1 0x21400143=0")
        assertEquals(false, off.brake)
        val missing = VehicleGateway.parseLine("EVOCAR_T t=1 0x214028c2=42")
        assertNull(missing.brake)
    }

    @Test
    fun parsesBrakeFromJsonDump() {
        val s = VehicleGateway.parseLine("{\"t\":1,\"0x21400143\": 1, \"0x21600101\": -3.5}")
        assertEquals(true, s.brake)
        assertEquals(-3.5, s.powerKw!!, 1e-9)
    }

    @Test
    fun regenThresholds() {
        assertFalse(VehicleGateway.State().regen)
        assertFalse(VehicleGateway.State(powerKw = -0.5, current = -0.9).regen)
        val u = VehicleGateway.VOLTAGE_ID to 355.0
        fun regen(amps: Double, rpm: Double?) = VehicleGateway.State(
            speedKmh = 40, powerKw = amps, raw = mapOf(u) + (rpm?.let { mapOf(VehicleGateway.ENGINE_RPM_ID to it) } ?: emptyMap())
        ).regen
        assertTrue(regen(-15.0, 0.0))
        assertFalse("шум", regen(-1.0, 0.0))
        assertFalse("заряжать может генератор", regen(-15.0, 1200.0))
        assertFalse("обороты неизвестны", regen(-15.0, null))
        // Раньше педаль газа 0x21600142 (всегда ≥ 0) считалась мощностью привода и прятала рекуперацию.
        assertTrue(VehicleGateway.State(speedKmh = 40, powerKw = -15.0, raw = mapOf(
            u, VehicleGateway.ENGINE_RPM_ID to 0.0, VehicleGateway.ACCEL_POS_ID to 0.0
        )).regen)
        assertFalse(VehicleGateway.State(powerKw = 12.0, current = 30.0).regen)
        assertFalse(VehicleGateway.isRegen(Double.NaN, Double.NaN, 0.0))
    }

    /** 23.12.2026 16:50: стоянка, ДВС или сеть заряжает ВВБ — это не рекуперация. */
    @Test
    fun chargingWhileStandingIsNotRegen() {
        val s = VehicleGateway.State(ts = 1L, powerKw = -20.0, speedKmh = 0, brake = false,
            raw = mapOf(VehicleGateway.VOLTAGE_ID to 355.0, VehicleGateway.ENGINE_RPM_ID to 0.0))
        assertFalse(s.regen)
        assertEquals(BrakeLampState.IDLE, brakeLampState(s))
        assertTrue(s.copy(speedKmh = 30).regen)
        assertEquals(BrakeLampState.REGEN, brakeLampState(s.copy(speedKmh = 30)))
        assertTrue("скорости нет — судим по мощности", s.copy(speedKmh = null).regen)
    }

    @Test
    fun brakeWinsOverRegenAndStaleIsUnknown() {
        assertEquals(BrakeLampState.BRAKE, BrakeLamp.state(true, brake = true, regen = true))
        assertEquals(BrakeLampState.REGEN, BrakeLamp.state(true, brake = false, regen = true))
        assertEquals("педаль неизвестна", BrakeLampState.UNKNOWN, BrakeLamp.state(true, brake = null, regen = true))
        assertEquals(BrakeLampState.IDLE, BrakeLamp.state(true, brake = false, regen = false))
        assertEquals(BrakeLampState.UNKNOWN, BrakeLamp.state(true, brake = null, regen = false))
        assertEquals(BrakeLampState.UNKNOWN, BrakeLamp.state(false, brake = true, regen = true))
    }

    @Test
    fun labels() {
        // Прочерк остался только для «нет данных»; строки — в BrakeCaption.
        assertEquals("педаль", BrakeLamp.label(BrakeLampState.BRAKE))
        assertEquals("рекуп.", BrakeLamp.label(BrakeLampState.REGEN))
        assertEquals("педаль", BrakeLamp.label(BrakeLampState.IDLE))
        assertEquals("—", BrakeLamp.label(BrakeLampState.UNKNOWN))
    }

    @Test
    fun pedalIsLitAccentAndRegenIsWarning() {
        assertEquals(BrakeLamp.COLOR_BRAKE, BrakeLamp.color(BrakeLampState.BRAKE))
        assertEquals(BrakeLamp.COLOR_WARN, BrakeLamp.color(BrakeLampState.REGEN))
        assertEquals(BrakeLamp.COLOR_IDLE, BrakeLamp.color(BrakeLampState.IDLE))
        assertEquals(BrakeLamp.COLOR_IDLE, BrakeLamp.color(BrakeLampState.UNKNOWN))

        assertEquals(BrakeLamp.COLOR_WARN, BrakeLamp.noteColor("не горят"))
        assertEquals(BrakeLamp.COLOR_WARN, BrakeLamp.noteColor("автостоп: сбой"))
        assertEquals(BrakeLamp.COLOR_WARN, BrakeLamp.noteColor("не горят · ПТФ: закрыто"))
        // Сбой и защита ПТФ-стопа (FogBrakeStatus.clusterNote) — предупреждение, не серым.
        assertEquals(BrakeLamp.COLOR_WARN, BrakeLamp.noteColor("ПТФ-стоп: сбой"))
        assertEquals(BrakeLamp.COLOR_WARN, BrakeLamp.noteColor("ПТФ-стоп: защита"))
        val muted = BrakeLamp.withAlpha(BrakeLamp.COLOR_IDLE, 0xCC)
        assertEquals(muted, BrakeLamp.noteColor("горят"))
        assertEquals(muted, BrakeLamp.noteColor("свободна"))
        assertEquals(muted, BrakeLamp.noteColor("ПТФ: горят"))
        // Недоступна — не сбой.
        assertEquals(muted, BrakeLamp.noteColor("ПТФ-стоп: нет связи"))
        assertEquals(muted, BrakeLamp.noteColor("ПТФ-стоп: закрыто"))
    }

    @Test
    fun paletteFollowsClusterSkin() {
        // Одноаргументные вызовы сохраняют старые цвета (тесты/превью).
        assertEquals(BrakeLamp.COLOR_BRAKE, BrakeLamp.color(BrakeLampState.BRAKE))
        assertEquals(BrakeLamp.COLOR_WARN, BrakeLamp.color(BrakeLampState.REGEN))
        assertEquals(BrakeLamp.COLOR_IDLE, BrakeLamp.color(BrakeLampState.IDLE))
        for (s in ClusterSkin.ALL) {
            val p = BrakePalette.of(s)
            assertEquals(s.id, s.danger, p.brake)
            assertEquals(s.id, s.warn, p.warn)
            assertEquals(s.id, s.muted, p.idle)
            assertEquals(s.id, s.cardTop, p.glassTop)
            assertEquals(s.id, s.cardBottom, p.glassBottom)
            assertEquals(s.id, ClusterSkin.withAlpha(s.outline, 0x3D), p.glassLine)
            assertEquals(s.id, ClusterSkin.withAlpha(s.cardBottom, 0xCC), p.body)
            assertEquals(s.id, p.brake, BrakeLamp.color(BrakeLampState.BRAKE, p))
            assertEquals(s.id, p.warn, BrakeLamp.color(BrakeLampState.REGEN, p))
            assertEquals(s.id, p.idle, BrakeLamp.color(BrakeLampState.IDLE, p))
            assertEquals(s.id, p.warn, BrakeLamp.noteColor("сбой", p))
            assertEquals(s.id, BrakeLamp.withAlpha(p.idle, 0xCC), BrakeLamp.noteColor("свободна", p))
        }
    }
}
