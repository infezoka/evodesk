package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Чистая логика обдува стекла: без Android, только команды. */
class ClimateDefrostTest {

    @Test
    fun turnsOnWhenCurrentlyOff() {
        val cmd = ClimateCommands.defrost(ClimateState(defrost = false), true)
        assertNotNull(cmd)
        assertEquals(ClimateControl.DEFROST, cmd!!.control)
        assertEquals("1", cmd.value)
        assertNull(ClimateCommands.validate(cmd))
    }

    @Test
    fun turnsOffWhenCurrentlyOn() {
        val cmd = ClimateCommands.defrost(ClimateState(defrost = true), false)
        assertEquals("0", cmd?.value)
    }

    @Test
    fun noCommandWhenStateUnknown() {
        assertNull(ClimateCommands.defrost(ClimateState(defrost = null), true))
    }

    @Test
    fun noCommandWhenAlreadyInTargetState() {
        assertNull(ClimateCommands.defrost(ClimateState(defrost = true), true))
        assertNull(ClimateCommands.defrost(ClimateState(defrost = false), false))
    }
}
