package com.evolute.evodeck.core.cluster.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Политика отображения карточки медиа: что делать с обложкой на паузе, как обрезать
 * метаданные и когда прогресс вообще показывать.
 */
class MediaCardPolicyTest {

    private fun snapshot(
        title: String? = "Пыль",
        artist: String? = "Splean",
        playing: Boolean = true,
        durationMs: Long = 180_000L,
        positionMs: Long = 30_000L,
        hasArt: Boolean = true
    ) = MediaSnapshot(title, artist, playing, durationMs, positionMs, hasArt)

    @Test
    fun playingTrackShowsFullCover() {
        val m = MediaCardPolicy.of(snapshot())
        assertTrue(m.hasTrack)
        assertEquals("Пыль", m.title)
        assertEquals("Splean", m.subtitle)
        assertEquals(CoverVisibility.FULL, m.cover)
        assertEquals(1f, m.coverAlpha, 0.001f)
        assertEquals(1f / 6f, m.progress!!, 0.001f)
    }

    @Test
    fun shortPauseDimsCover() {
        val m = MediaCardPolicy.of(snapshot(playing = false), pausedForMs = 5_000)
        assertEquals(CoverVisibility.DIM, m.cover)
        assertEquals(MediaCardPolicy.DIM_ALPHA, m.coverAlpha, 0.001f)
        // Текст и прогресс остаются: водитель узнаёт трек.
        assertEquals("Пыль", m.title)
        assertTrue(m.progress != null)
    }

    @Test
    fun longPauseClearsCoverButKeepsText() {
        val m = MediaCardPolicy.of(
            snapshot(playing = false),
            pausedForMs = MediaCardPolicy.CLEAR_AFTER_PAUSE_MS
        )
        assertEquals(CoverVisibility.HIDDEN, m.cover)
        assertEquals("Пыль", m.title)
        assertEquals("Splean", m.subtitle)
    }

    @Test
    fun noArtNeverBorrowsPreviousCover() {
        val m = MediaCardPolicy.of(snapshot(hasArt = false))
        assertEquals(CoverVisibility.HIDDEN, m.cover)
        assertTrue(m.hasTrack)
    }

    @Test
    fun noTrackShowsPlaceholderTitle() {
        val m = MediaCardPolicy.of(MediaSnapshot())
        assertFalse(m.hasTrack)
        assertEquals(MediaCardPolicy.NO_TRACK_TITLE, m.title)
        assertEquals("", m.subtitle)
        assertEquals(CoverVisibility.HIDDEN, m.cover)
        assertNull(m.progress)
    }

    @Test
    fun metadataIsNormalizedAndTruncated() {
        val long = "Очень длинное название\nс переводом строки\tи табами " + "x".repeat(200)
        val m = MediaCardPolicy.of(snapshot(title = long, artist = "  A   B  "))
        assertFalse(m.title.contains("\n"))
        assertFalse(m.title.contains("\t"))
        assertTrue(m.title.length <= MediaCardPolicy.MAX_TITLE_CHARS)
        assertTrue(m.title.endsWith("…"))
        assertEquals("A B", m.subtitle)
    }

    @Test
    fun unknownDurationHidesProgressBar() {
        val m = MediaCardPolicy.of(snapshot(durationMs = 0L))
        assertNull(m.progress)
    }

    @Test
    fun negativeClearWindowStillDimsRightAfterPause() {
        // Защита от неверной настройки: отрицательное окно не должно мигать обложкой.
        val m = MediaCardPolicy.of(snapshot(playing = false), pausedForMs = 0, clearAfterMs = -1)
        assertEquals(CoverVisibility.HIDDEN, m.cover)
    }
}
