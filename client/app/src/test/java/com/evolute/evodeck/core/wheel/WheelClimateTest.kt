package com.evolute.evodeck.core.wheel

import com.evolute.evodeck.core.climate.Airflow
import com.evolute.evodeck.core.climate.ClimatePolicy
import com.evolute.evodeck.core.climate.ClimateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Климат с кнопки руля — только готовые команды `core/climate`; неизвестный
 * снимок не превращается в «слепую» запись.
 */
class WheelClimateTest {

    private fun state(
        target: Double? = 22.0,
        fan: Int? = 3,
        airflow: Airflow? = Airflow.FACE,
        ac: Boolean? = true,
        auto: Boolean? = false,
        defrost: Boolean? = false,
        power: Boolean? = true,
        recirc: Boolean? = null,
        rearDefrost: Boolean? = null
    ) = ClimateState(
        targetTemp = target,
        fan = fan,
        airflow = airflow,
        ac = ac,
        auto = auto,
        defrost = defrost,
        power = power,
        recirc = recirc,
        rearDefrost = rearDefrost,
        receivedAt = 1_000L
    )

    @Test
    fun temperatureStepsHalfDegree() {
        val up = WheelClimate.command(WheelAction.CLIMATE_TEMP_UP, state(target = 22.0))!!
        assertEquals("ID_HVAC_TEMP_FL", up.key)
        assertEquals("22.50000", up.value)

        val down = WheelClimate.command(WheelAction.CLIMATE_TEMP_DOWN, state(target = 22.0))!!
        assertEquals("21.50000", down.value)
    }

    @Test
    fun temperatureStepKeepsCardShift() {
        val t = com.evolute.evodeck.core.climate.ClimateTuning(loopC = 9.0)
        fun wire(a: WheelAction, target: Double) = WheelClimate.command(a, state(target = target), t)!!.value
        // В машине 31 = выбрано 22: шаг от 22, а не ещё раз +9.
        assertEquals("31.50000", wire(WheelAction.CLIMATE_TEMP_UP, 31.0))
        assertEquals("30.50000", wire(WheelAction.CLIMATE_TEMP_DOWN, 31.0))
        // Ниже выбранных 17 руль не уводит.
        assertEquals("26.00000", wire(WheelAction.CLIMATE_TEMP_DOWN, 26.0))
    }

    @Test
    fun unknownTargetTempMeansNoCommand() {
        assertNull(WheelClimate.command(WheelAction.CLIMATE_TEMP_UP, state(target = null)))
        assertNull(WheelClimate.command(WheelAction.CLIMATE_TEMP_DOWN, state(target = null)))
    }

    @Test
    fun fanWrapsAroundInsteadOfSticking() {
        assertEquals(4, WheelClimate.fanStep(3, up = true))
        assertEquals(2, WheelClimate.fanStep(3, up = false))
        assertEquals(1, WheelClimate.fanStep(9, up = true))
        assertEquals(9, WheelClimate.fanStep(1, up = false))
        assertNull(WheelClimate.fanStep(null, up = true))

        assertEquals(
            "4",
            WheelClimate.command(WheelAction.CLIMATE_FAN_UP, state(fan = 3))!!.value
        )
    }

    @Test
    fun airflowGoesToNextCycleMode() {
        val cmd = WheelClimate.command(WheelAction.CLIMATE_AIRFLOW_NEXT, state(airflow = Airflow.FACE))!!
        assertEquals(Airflow.FACE_FOOT.adapterValue.toString(), cmd.value)
        // Неизвестный текущий режим — шагать не от чего.
        assertNull(WheelClimate.command(WheelAction.CLIMATE_AIRFLOW_NEXT, state(airflow = null)))
    }

    @Test
    fun togglesUseKnownState() {
        assertNotNull(WheelClimate.command(WheelAction.CLIMATE_AC, state(ac = false)))
        assertEquals("1", WheelClimate.command(WheelAction.CLIMATE_AC, state(ac = false))!!.value)
        assertEquals("0", WheelClimate.command(WheelAction.CLIMATE_AC, state(ac = true))!!.value)
        // A/C уже такой, как просят, — команда не нужна.
        assertNull(WheelClimate.command(WheelAction.CLIMATE_AC, state(ac = null)))

        assertEquals("1", WheelClimate.command(WheelAction.CLIMATE_DEFROST, state(defrost = false))!!.value)
        assertEquals("0", WheelClimate.command(WheelAction.CLIMATE_DEFROST, state(defrost = true))!!.value)
    }

    @Test
    fun autoIsToggle() {
        assertEquals("1", WheelClimate.command(WheelAction.CLIMATE_AUTO, state(auto = true))!!.value)
        assertEquals("1", WheelClimate.command(WheelAction.CLIMATE_AUTO, state(auto = false))!!.value)
    }

    @Test
    fun recircTogglesByStatus() {
        assertNull(WheelClimate.command(WheelAction.CLIMATE_RECIRC, state()))
        assertEquals("1", WheelClimate.command(WheelAction.CLIMATE_RECIRC, state(recirc = false))!!.value)
        assertEquals("0", WheelClimate.command(WheelAction.CLIMATE_RECIRC, state(recirc = true))!!.value)
    }

    @Test
    fun nonClimateActionsProduceNothing() {
        assertNull(WheelClimate.command(WheelAction.VOLUME_UP, state()))
        assertNull(WheelClimate.command(WheelAction.VOICE, state()))
        assertNull(WheelClimate.control(WheelAction.MEDIA_NEXT))
    }

    @Test
    fun staleVehicleSnapshotIsNotUsedForWheelClimate() {
        val now = 100_000L
        val raw = mapOf(
            com.evolute.evodeck.core.climate.ClimateSignals.TARGET_FL to 22.0,
            com.evolute.evodeck.core.climate.ClimateSignals.POWER to 1.0
        )
        val fresh = com.evolute.evodeck.core.VehicleGateway.State(raw = raw, ts = now - 500)
        val stale = fresh.copy(ts = now - com.evolute.evodeck.core.climate.ClimateLimits.STALE_MS - 1)
        val confirmed = setOf(com.evolute.evodeck.core.climate.ClimateControl.TEMP)
        assertEquals(
            true,
            ClimatePolicy.availability(
                com.evolute.evodeck.core.climate.ClimateControl.TEMP, true, confirmed,
                WheelClimate.stateOf(fresh), now
            ).enabled
        )
        val av = ClimatePolicy.availability(
            com.evolute.evodeck.core.climate.ClimateControl.TEMP, true, confirmed,
            WheelClimate.stateOf(stale), now
        )
        assertEquals(false, av.enabled)
        assertEquals("данные машины устарели", av.reason)
    }
}
