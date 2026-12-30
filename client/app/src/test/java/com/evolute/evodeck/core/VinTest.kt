package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** VIN для presale: 17 символов A-Z/0-9 без I/O/Q, регистр и пробелы нормализуются. */
class VinTest {

    @Test
    fun validVinNormalized() {
        assertTrue(Vin.isValid("xtest000000000001"))
        assertEquals("XTEST000000000001", Vin.normalize("  xtest000000000001 "))
    }

    @Test
    fun rejectsBadVin() {
        assertFalse(Vin.isValid(""))
        assertFalse(Vin.isValid("XTEST00000000000")) // 16
        assertFalse(Vin.isValid("XTEST0000000000034")) // 18
        assertFalse(Vin.isValid("XTEST00000000000I")) // I запрещена
        assertFalse(Vin.isValid("XTEST00000000000O")) // O запрещена
        assertFalse(Vin.isValid("XTEST00000000000Q")) // Q запрещена
        assertFalse(Vin.isValid("XTEST00000000000-")) // дефис
    }
}
