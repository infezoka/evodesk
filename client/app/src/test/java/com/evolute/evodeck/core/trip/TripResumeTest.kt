package com.evolute.evodeck.core.trip

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TripResumeTest {
    private lateinit var dir: File
    private val now = 1_700_000_000_000L

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("trips").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun sample(ts: Long, v: Double = 60.0) =
        TripSample(ts, v, -10.0, 355.0, 0.0, 0.0, 80.0, 100, 70.0)

    /** Поездка, закончившаяся [agoMs] назад: CSV + sidecar, как после TripLogger.stop(). */
    private fun trip(name: String, agoMs: Long): Pair<File, TripStats> {
        val acc = TripAccumulator()
        val end = now - agoMs
        var t = end - 60_000L
        while (t <= end) {
            acc.feed(sample(t)); t += 200L
        }
        val st = acc.stats()
        val csv = File(dir, "$name.csv").apply { writeText(TripCsv.HEADER + "\n" + "x".repeat(600) + "\n") }
        TripStore.writeAtomic(TripStore.sidecar(csv), TripStatsCodec.fileText(st))
        return csv to st
    }

    @Test
    fun withinWindowResumesSameFileAndContinuesCounting() {
        val (csv, st) = trip("trip_20260101_100000", agoMs = 3 * 60_000L)
        val c = TripResume.find(dir, now)
        assertNotNull(c)
        assertEquals(csv, c!!.csv)
        assertEquals(st.startWall, c.stats.startWall)

        // Накопитель продолжает счёт: пробег растёт от сохранённого, пауза — разрыв.
        val acc = TripAccumulator.restore(c.stats)
        var t = now
        while (t <= now + 60_000L) {
            acc.feed(sample(t)); t += 200L
        }
        val after = acc.stats()
        assertEquals(st.startWall, after.startWall)
        assertTrue(after.distanceKm > st.distanceKm + 0.9)
        assertTrue(after.gapMs >= 3 * 60_000L)
        // Ровно один CSV — поездка не раздробилась.
        assertEquals(1, dir.listFiles { f -> f.name.endsWith(".csv") }!!.size)
    }

    @Test
    fun afterWindowStartsNewTrip() {
        trip("trip_20260101_100000", agoMs = TripResume.WINDOW_MS + 60_000L)
        assertNull(TripResume.find(dir, now))
    }

    @Test
    fun manuallyClosedTripIsNotResumed() {
        val (csv, _) = trip("trip_20260101_100000", agoMs = 60_000L)
        TripResume.markClosed(csv)
        assertNull(TripResume.find(dir, now))
    }

    @Test
    fun liveStatsOfSameTripIsPreferredOtherTripIgnored() {
        val (csv, st) = trip("trip_20260101_100000", agoMs = 60_000L)
        val fresher = st.copy(endWall = st.endWall + 5_000L, distanceKm = st.distanceKm + 0.1)
        assertEquals(fresher, TripResume.choose(csv, st, fresher, now)!!.stats)
        val other = fresher.copy(startWall = st.startWall + 1)
        assertEquals(st, TripResume.choose(csv, st, other, now)!!.stats)
    }

    @Test
    fun emptyTripOrFutureEndIsNotResumed() {
        val csv = File(dir, "trip_x.csv").apply { writeText("h\n") }
        assertNull(TripResume.choose(csv, TripStats(), null, now))
        assertNull(TripResume.choose(csv, TripStats(startWall = now, endWall = now + 60_000L), null, now))
        assertNull(TripResume.choose(null, TripStats(startWall = 1, endWall = now), null, now))
    }

    /** 23.12.2026: сон 12:31–13:41 без остановки записи склеил две поездки в одну. */
    @Test
    fun longSleepWithoutStopEndsTrip() {
        val w = TripResume.WINDOW_MS
        assertTrue(TripResume.pauseEndsTrip(1_000L, 1_000L + 70 * 60_000L))
        assertEquals(false, TripResume.pauseEndsTrip(1_000L, 1_000L + w))
        assertEquals("первый кадр сессии", false, TripResume.pauseEndsTrip(0L, 70 * 60_000L))
        assertEquals("нет метки приёма", false, TripResume.pauseEndsTrip(1_000L, 0L))
    }
}
