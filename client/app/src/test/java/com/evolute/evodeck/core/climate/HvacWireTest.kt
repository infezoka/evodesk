package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ответы TCP-канала демона климата: `OK`, `FAN`, `ERR` (см. `EvoHvacDaemon.java`). */
class HvacWireTest {

    @Test
    fun `ok reply means the command was executed`() {
        assertTrue(HvacWire.ok("OK 12"))
        assertTrue(HvacWire.ok("OK 0"))
        assertFalse(HvacWire.ok("FAN 3"))
        assertFalse(HvacWire.ok(null))
    }

    @Test
    fun `error text is extracted without the prefix`() {
        assertEquals("boom", HvacWire.error("ERR boom"))
        assertEquals("", HvacWire.error("ERR"))
        assertNull(HvacWire.error("OK 5"))
        assertNull(HvacWire.error(null))
    }

    @Test
    fun `fan level is parsed and the unknown marker is rejected`() {
        assertEquals(5, HvacWire.fan("FAN 5"))
        assertEquals(9, HvacWire.fan("FAN 9"))
        assertNull("FAN -1 = уровень неизвестен", HvacWire.fan("FAN -1"))
        assertNull(HvacWire.fan("FAN 0"))
        assertNull(HvacWire.fan("OK 3"))
        assertNull(HvacWire.fan(null))
    }

    @Test
    fun `daemon port is a valid user port`() {
        assertTrue(HvacDaemon.PORT in 1024..65535)
        assertEquals("порт должен совпадать с EvoHvacDaemon.PORT", 47654, HvacDaemon.PORT)
    }
}
