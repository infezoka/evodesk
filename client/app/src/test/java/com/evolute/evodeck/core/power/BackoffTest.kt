package com.evolute.evodeck.core.power

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackoffTest {

    @Test
    fun growsExponentiallyAndCapsAtCeiling() {
        val b = Backoff(500L, 30_000L)
        val seq = (1..10).map { b.next() }
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L, 30_000L, 30_000L), seq)
        assertTrue(seq.all { it <= 30_000L })
        assertEquals(10, b.attempts)
    }

    @Test
    fun resetReturnsToInitial() {
        val b = Backoff(2_000L, 60_000L)
        repeat(20) { b.next() }
        assertEquals(60_000L, b.current)
        b.reset()
        assertEquals(0, b.attempts)
        assertEquals(2_000L, b.next())
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCeilingBelowInitial() {
        Backoff(1_000L, 500L)
    }
}
