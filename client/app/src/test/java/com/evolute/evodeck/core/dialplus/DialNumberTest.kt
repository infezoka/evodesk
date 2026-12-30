package com.evolute.evodeck.core.dialplus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DialNumberTest {

    private fun fix(s: String?) = DialNumber.fixNumber(s)

    @Test fun plus79() {
        assertEquals("+79123456789", fix("79123456789"))
        assertEquals("+79123456789", fix(" 79123456789 "))
        assertEquals("+79123456789", fix("7 (912) 345-67-89"))
        assertEquals("+79123456789", fix("7.912.345.67.89"))
    }

    @Test fun eightAndNineBecomePlus7() {
        assertEquals("+79123456789", fix("89123456789"))
        assertEquals("+78001234567", fix("88001234567"))
        assertEquals("+79123456789", fix("8 (912) 345-67-89"))
        assertEquals("+79123456789", fix("9123456789"))
        assertEquals("+79123456789", fix("912-345-67-89"))
    }

    @Test fun foreignWithoutPlus() {
        assertEquals("+375291234567", fix("375291234567"))
        assertEquals("+4915112345678", fix("4915112345678"))
    }

    @Test fun plusStays() {
        assertEquals("+79123456789", fix("+79123456789"))
        assertEquals("+7 912 345-67-89", fix("+7 912 345-67-89"))
        assertEquals("+79123456789", fix("  +79123456789"))
    }

    @Test fun shortServiceOddUntouched() {
        assertEquals("112", fix("112"))
        assertEquals("900", fix("900"))
        assertEquals("0611", fix("0611"))
        assertEquals("*100#", fix("*100#"))
        assertEquals("#31#79123456789", fix("#31#79123456789"))
        assertEquals("79123456789,123", fix("79123456789,123"))
        assertEquals("79123456789;123", fix("79123456789;123"))
        assertEquals("0049151123456", fix("0049151123456"))
        assertEquals("8123456789", fix("8123456789"))
        assertEquals("7912345678", fix("7912345678"))
        assertEquals("1234567890123456", fix("1234567890123456"))
        assertEquals("", fix(""))
        assertNull(fix(null))
    }

    @Test fun needsFix() {
        assertTrue(DialNumber.needsFix("89123456789"))
        assertTrue(DialNumber.needsFix("79123456789"))
        assertFalse(DialNumber.needsFix("+79123456789"))
        assertFalse(DialNumber.needsFix(" 112 "))
        assertFalse(DialNumber.needsFix(null))
    }

    @Test fun mask() {
        assertEquals("79•••••••89", DialNumber.maskNumber("79123456789"))
        assertEquals("•••", DialNumber.maskNumber("112"))
    }
}
