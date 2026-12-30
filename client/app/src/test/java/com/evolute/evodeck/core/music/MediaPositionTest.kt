package com.evolute.evodeck.core.music

import com.evolute.evodeck.core.advancePosition
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Экстраполяция позиции медиа ([advancePosition]) — та же логика, что
 * `MediaMonitor.State.positionNow()` и `seekTo`, но без Android-зависимостей.
 */
class MediaPositionTest {

    @Test
    fun playingAdvancesFromSample() {
        assertEquals(
            12_500L,
            advancePosition(10_000L, 2_500L, playing = true, durationMs = 180_000L)
        )
    }

    @Test
    fun pausedFreezesPosition() {
        assertEquals(
            10_000L,
            advancePosition(10_000L, 5_000L, playing = false, durationMs = 180_000L)
        )
    }

    @Test
    fun clampsToDuration() {
        assertEquals(
            180_000L,
            advancePosition(179_000L, 5_000L, playing = true, durationMs = 180_000L)
        )
    }

    @Test
    fun unknownDurationIsNotClamped() {
        assertEquals(
            25_000L,
            advancePosition(20_000L, 5_000L, playing = true, durationMs = 0L)
        )
    }

    @Test
    fun negativeInputsAreTreatedAsZero() {
        assertEquals(0L, advancePosition(-1_000L, -5_000L, playing = true, durationMs = 0L))
        assertEquals(3_000L, advancePosition(3_000L, -1_000L, playing = true, durationMs = 0L))
    }
}
