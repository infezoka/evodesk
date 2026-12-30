package com.evolute.evodeck.scenario

import com.evolute.evodeck.core.climate.ClimateMath
import com.evolute.evodeck.core.climate.ClimateTuning
import org.junit.Assert.assertEquals
import org.junit.Test

/** Сценарий «уставка климата» применяет то же смещение, что карточка ([ClimateTuning.wire]). */
class ScenarioClimateTempTest {

    @Test
    fun noBiasSendsValueAsIs() {
        assertEquals(ClimateMath.adapterTemp(22.0), scenarioTempWire(22.0, ClimateTuning()))
    }

    @Test
    fun biasIsAddedLikeCard() {
        val t = ClimateTuning(biasC = 1.5).validated()
        assertEquals(ClimateMath.adapterTemp(23.5), scenarioTempWire(22.0, t))
        val minus = ClimateTuning(biasC = -2.0).validated()
        assertEquals(ClimateMath.adapterTemp(20.0), scenarioTempWire(22.0, minus))
    }

    @Test
    fun resultClampedToHvacRange() {
        val up = ClimateTuning(biasC = 10.0).validated()
        assertEquals(ClimateMath.adapterTemp(32.0), scenarioTempWire(28.0, up))
        val down = ClimateTuning(biasC = -10.0).validated()
        assertEquals(ClimateMath.adapterTemp(17.0), scenarioTempWire(20.0, down))
    }

    @Test
    fun sensorCompensationIsAddedOnce() {
        assertEquals(ClimateMath.adapterTemp(31.0), scenarioTempWire(22.0, ClimateTuning(loopC = 9.0)))
        assertEquals(ClimateMath.adapterTemp(24.5), scenarioTempWire(22.0, ClimateTuning(biasC = 1.5, loopC = 1.0)))
        assertEquals(ClimateMath.adapterTemp(32.0), scenarioTempWire(28.0, ClimateTuning(loopC = 9.0)))
    }

    @Test
    fun matchesCardWireForWholeRange() {
        val t = ClimateTuning(biasC = 0.5).validated()
        var v = 17.0
        while (v <= 32.0) {
            assertEquals("уставка $v", ClimateMath.adapterTemp(t.wire(v)!!), scenarioTempWire(v, t))
            v += 0.5
        }
    }
}
