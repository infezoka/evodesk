package com.evolute.evodeck.core.trip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TripLiveBusTest {
    @get:Rule
    val tmp = TemporaryFolder()
    @Test
    fun frameRoundTripKeepsMultilineStats() {
        val text = "v=2\nstartWall=1\nendWall=2\n"
        val f = TripLiveBus.Frame(11L, 7L, 1234L, text)
        assertEquals(f, TripLiveBus.decode(TripLiveBus.encode(f)))
    }

    @Test
    fun newerUsesTimeThenSeqWithinEpoch() {
        val a = TripLiveBus.Frame(1L, 5L, 1000L, "a")
        assertTrue(TripLiveBus.isNewer(a, null))
        assertFalse(TripLiveBus.isNewer(a, a))
        assertFalse(TripLiveBus.isNewer(a.copy(seq = 4L), a))
        assertTrue(TripLiveBus.isNewer(a.copy(seq = 6L), a))
        assertFalse(TripLiveBus.isNewer(a.copy(at = 999L), a))
        assertTrue(TripLiveBus.isNewer(a.copy(at = 1001L), a))
        val newerEpoch = TripLiveBus.Frame(2L, 1L, 1000L, "b")
        assertTrue(TripLiveBus.isNewer(newerEpoch, a))
    }

    @Test
    fun newestWithoutSidecarIsActiveOnlyWhileFresh() {
        val dir = tmp.newFolder("trips-active")
        val csv = File(dir, "trip_1.csv").apply { writeText("x") }
        val now = csv.lastModified()
        assertTrue(TripStore.looksActive(csv, now))
        assertTrue(TripStore.looksActive(csv, now + TripStore.ACTIVE_GRACE_MS))
        assertFalse(TripStore.looksActive(csv, now + TripStore.ACTIVE_GRACE_MS + 1))
        File(dir, "trip_1.stats").writeText("v=2")
        assertFalse(TripStore.looksActive(csv, now))
    }

    @Test
    fun flushThresholdIs64KiB() {
        assertFalse(com.evolute.evodeck.core.TripLogger.shouldFlushCsv(64 * 1024 - 1))
        assertTrue(com.evolute.evodeck.core.TripLogger.shouldFlushCsv(64 * 1024))
    }

    @Test
    fun malformedFrameIgnored() {
        assertNull(TripLiveBus.decode("1\t2"))
        assertNull(TripLiveBus.decode("x\t2\t3\tYQ=="))
        assertNull(TripLiveBus.decode("1\tx\t3\tYQ=="))
        assertNull(TripLiveBus.decode("1\t2\t3\t!!!"))
        assertNull(TripLiveBus.decode("1\t2\t3"))
    }
}
