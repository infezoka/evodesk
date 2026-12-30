package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Пресеты климата: только подтверждённые команды и только по известным сигналам. */
class ClimatePresetTest {

    private fun controls(list: List<ClimateCommand>): List<ClimateControl> = list.map { it.control }

    @Test
    fun defrostTurnsOnAndAddsMaxFan() {
        val state = ClimateState(defrost = false, fan = 2)
        val cmds = ClimatePreset.commands(ClimatePreset.DEFROST, state)

        assertEquals(listOf(ClimateControl.DEFROST, ClimateControl.FAN), controls(cmds))
        assertEquals("1", cmds[0].value)
        assertEquals(ClimateLimits.FAN_MAX.toString(), cmds[1].value)
        assertTrue(ClimatePreset.available(ClimatePreset.DEFROST, state))
    }

    @Test
    fun defrostAlreadyOnKeepsFanOnly() {
        val state = ClimateState(defrost = true, fan = 9)
        val cmds = ClimatePreset.commands(ClimatePreset.DEFROST, state)

        assertEquals(listOf(ClimateControl.FAN), controls(cmds))
        assertEquals(ClimateLimits.FAN_MAX.toString(), cmds[0].value)
    }

    @Test
    fun defrostWithoutKnownSignalsIsEmpty() {
        assertTrue(ClimatePreset.commands(ClimatePreset.DEFROST, ClimateState()).isEmpty())
        assertFalse(ClimatePreset.available(ClimatePreset.DEFROST, ClimateState()))
    }

    @Test
    fun comfortSendsKnownCommandsInOrder() {
        val state = ClimateState(targetTemp = 20.0, ac = false, fan = 2)
        val cmds = ClimatePreset.commands(ClimatePreset.COMFORT, state)

        assertEquals(listOf(ClimateControl.TEMP, ClimateControl.AC, ClimateControl.FAN), controls(cmds))
        assertEquals("22.00000", cmds[0].value)
        assertEquals("1", cmds[1].value)
        assertEquals("3", cmds[2].value)
        cmds.forEach { assertNull(ClimateCommands.validate(it)) }
    }

    @Test
    fun comfortSkipsAlreadySetValues() {
        val state = ClimateState(targetTemp = 22.0, ac = true, fan = 5)
        val cmds = ClimatePreset.commands(ClimatePreset.COMFORT, state)

        // Уставка уже 22, A/C уже включён — остаётся только вентилятор.
        assertEquals(listOf(ClimateControl.FAN), controls(cmds))
        assertEquals("3", cmds[0].value)
    }

    @Test
    fun comfortUsesOnlyKnownSignals() {
        assertEquals(
            listOf(ClimateControl.AC),
            controls(ClimatePreset.commands(ClimatePreset.COMFORT, ClimateState(ac = false)))
        )
        assertEquals(
            listOf(ClimateControl.FAN),
            controls(ClimatePreset.commands(ClimatePreset.COMFORT, ClimateState(fan = 2)))
        )
        assertEquals(
            listOf(ClimateControl.TEMP),
            controls(ClimatePreset.commands(ClimatePreset.COMFORT, ClimateState(targetTemp = 20.0)))
        )
    }

    @Test
    fun ecoSendsKnownCommandsInOrder() {
        val state = ClimateState(targetTemp = 20.0, ac = false, fan = 1)
        val cmds = ClimatePreset.commands(ClimatePreset.ECO, state)

        assertEquals(listOf(ClimateControl.TEMP, ClimateControl.AC, ClimateControl.FAN), controls(cmds))
        assertEquals("24.00000", cmds[0].value)
        assertEquals("1", cmds[1].value)
        assertEquals("2", cmds[2].value)
        cmds.forEach { assertNull(ClimateCommands.validate(it)) }
    }

    @Test
    fun emptyStateHasNoCommands() {
        val empty = ClimateState()
        ClimatePreset.entries.forEach { preset ->
            assertTrue(
                "пресет ${preset.name} не должен слать команд без данных",
                ClimatePreset.commands(preset, empty).isEmpty()
            )
            assertFalse(ClimatePreset.available(preset, empty))
        }
    }
}
