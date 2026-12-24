package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Держатели потока VehicleGateway: уход одного экрана не гасит поток остальным. */
class FeedOwnersTest {

    @Test
    fun emptyIsNotWanted() {
        assertFalse(FeedOwners().wanted)
    }

    @Test
    fun releaseOfOneKeepsOthers() {
        val o = FeedOwners().add("home").add(VehicleGateway.DEFAULT_OWNER)
        val left = o.remove("home")
        assertTrue("голос/дашборд держат поток", left.wanted)
        assertEquals(setOf(VehicleGateway.DEFAULT_OWNER), left.names)
    }

    @Test
    fun lastReleaseStops() {
        val o = FeedOwners().add("home").remove("home")
        assertFalse(o.wanted)
    }

    @Test
    fun repeatedAddIsOneHolder() {
        val o = FeedOwners().add("home").add("home")
        assertEquals(1, o.names.size)
        assertFalse(o.remove("home").wanted)
    }

    @Test
    fun releaseOfUnknownIsNoop() {
        val o = FeedOwners().add("signal-lab")
        assertSame(o, o.remove("home"))
        assertTrue(o.wanted)
    }
}
