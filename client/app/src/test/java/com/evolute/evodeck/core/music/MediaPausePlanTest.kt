package com.evolute.evodeck.core.music

import android.media.session.PlaybackState
import com.evolute.evodeck.core.MediaPausePlan
import com.evolute.evodeck.core.MediaPauseStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Пауза с руля с проверкой и обходами (StreamTube не вставал на паузу, 2026-12-23). */
class MediaPausePlanTest {

    @Test
    fun transportFirstThenServiceThenSessionThenSystemKey() {
        assertEquals(
            listOf(
                MediaPauseStep.TRANSPORT, MediaPauseStep.SERVICE_BUTTON,
                MediaPauseStep.SESSION_BUTTON, MediaPauseStep.AUDIO_KEY
            ),
            MediaPausePlan.steps(hasService = true, transportDeaf = false)
        )
        // Кинопоиск/ЯМ без MediaSessionService: transport → кнопка в сессию → системная PAUSE.
        assertEquals(
            listOf(MediaPauseStep.TRANSPORT, MediaPauseStep.SESSION_BUTTON, MediaPauseStep.AUDIO_KEY),
            MediaPausePlan.steps(hasService = false, transportDeaf = false)
        )
    }

    @Test
    fun deafPackageStartsWithButtonsTransportKeptBeforeSystemKey() {
        assertEquals(
            listOf(
                MediaPauseStep.SERVICE_BUTTON, MediaPauseStep.SESSION_BUTTON,
                MediaPauseStep.TRANSPORT, MediaPauseStep.AUDIO_KEY
            ),
            MediaPausePlan.steps(hasService = true, transportDeaf = true)
        )
        // Системная клавиша всегда последняя.
        assertEquals(MediaPauseStep.AUDIO_KEY, MediaPausePlan.steps(hasService = false, transportDeaf = true).last())
    }

    @Test
    fun stillPlayingMeansNextStep() {
        assertTrue(MediaPausePlan.stillPlaying(PlaybackState.STATE_PLAYING))
        assertTrue(MediaPausePlan.stillPlaying(PlaybackState.STATE_BUFFERING))
        assertFalse(MediaPausePlan.stillPlaying(PlaybackState.STATE_PAUSED))
        assertFalse(MediaPausePlan.stillPlaying(PlaybackState.STATE_STOPPED))
        assertFalse(MediaPausePlan.stillPlaying(null))
    }

    @Test
    fun deafOnlyWhenTransportFailedAndOwnChannelHelped() {
        val steps = MediaPausePlan.steps(hasService = true, transportDeaf = false)
        assertFalse(MediaPausePlan.markDeafAfter(steps, 0)) // transport сработал (Кинопоиск)
        assertTrue(MediaPausePlan.markDeafAfter(steps, 1)) // помог сервис media3
        assertTrue(MediaPausePlan.markDeafAfter(steps, 2)) // помогла кнопка в сессию
        assertFalse(MediaPausePlan.markDeafAfter(steps, 3)) // системная клавиша — не доказательство
        // Уже глухой — повторно не помечаем.
        assertFalse(MediaPausePlan.markDeafAfter(MediaPausePlan.steps(hasService = true, transportDeaf = true), 1))
    }
}
