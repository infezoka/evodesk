package com.evolute.evodeck.core.cluster.media

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Отсчёт паузы для обложки на приборке (`MediaCardPolicy.CLEAR_AFTER_PAUSE_MS`).
 * Проверяем сценарии моста, на которых обложка «залипала»: старт на уже
 * paused-сессии и смена paused-трека A→B.
 */
class PauseClockTest {

    private val now = 1_000_000L

    @Test
    fun `playing session has no pause`() {
        assertEquals(0L, PauseClock.initial(now, playing = true))
        assertEquals(0L, PauseClock.update(now, previous = 5L, startedPlaying = true, sameTrack = true, playing = true))
    }

    @Test
    fun `bridge started on a paused session counts the pause from now`() {
        val pausedAt = PauseClock.initial(now, playing = false)
        assertEquals(now, pausedAt)
        // Через минуту политика уже убирает обложку, а не держит DIM вечно.
        val pausedFor = 61_000L
        val model = MediaCardPolicy.of(
            MediaSnapshot(title = "Track", artist = "Artist", hasArt = true, playing = false),
            pausedFor
        )
        assertEquals(CoverVisibility.HIDDEN, model.cover)
        val fresh = MediaCardPolicy.of(
            MediaSnapshot(title = "Track", artist = "Artist", hasArt = true, playing = false),
            0L
        )
        assertEquals(CoverVisibility.DIM, fresh.cover)
    }

    @Test
    fun `pause keeps its start while the same track stays paused`() {
        assertEquals(
            now - 30_000L,
            PauseClock.update(now, previous = now - 30_000L, startedPlaying = false, sameTrack = true, playing = false)
        )
    }

    @Test
    fun `pause starts when playback stops`() {
        assertEquals(
            now,
            PauseClock.update(now, previous = 0L, startedPlaying = true, sameTrack = true, playing = false)
        )
    }

    @Test
    fun `switch between two paused tracks restarts the pause`() {
        assertEquals(
            now,
            PauseClock.update(now, previous = now - 120_000L, startedPlaying = false, sameTrack = false, playing = false)
        )
    }

    @Test
    fun `unknown start of a pause falls back to now`() {
        assertEquals(
            now,
            PauseClock.update(now, previous = 0L, startedPlaying = false, sameTrack = true, playing = false)
        )
    }

    @Test
    fun `resume clears the pause`() {
        assertEquals(
            0L,
            PauseClock.update(now, previous = now - 10_000L, startedPlaying = false, sameTrack = true, playing = true)
        )
    }
}
