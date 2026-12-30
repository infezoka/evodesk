package com.evolute.evodeck.core.music

import com.evolute.evodeck.core.MediaStartPlan
import com.evolute.evodeck.core.MediaStartStep
import org.junit.Assert.assertEquals
import org.junit.Test

/** Цепочка запуска воспроизведения без открытия UI плеера (Яндекс Музыка). */
class MediaStartPlanTest {

    @Test
    fun fullChainInOrder() {
        assertEquals(
            listOf(
                MediaStartStep.SESSION_PLAY, MediaStartStep.BROWSER_PLAY,
                MediaStartStep.MEDIA_BUTTON, MediaStartStep.AUDIO_KEY
            ),
            MediaStartPlan.steps(hasSession = true, hasBrowserService = true, hasButtonReceiver = true)
        )
    }

    @Test
    fun coldStartWithoutSessionGoesToBrowser() {
        assertEquals(
            listOf(MediaStartStep.BROWSER_PLAY, MediaStartStep.MEDIA_BUTTON, MediaStartStep.AUDIO_KEY),
            MediaStartPlan.steps(hasSession = false, hasBrowserService = true, hasButtonReceiver = true)
        )
    }

    @Test
    fun systemKeyIsAlwaysLastResort() {
        assertEquals(
            listOf(MediaStartStep.AUDIO_KEY),
            MediaStartPlan.steps(hasSession = false, hasBrowserService = false, hasButtonReceiver = false)
        )
    }

    /** Кинопоиск/StreamTube: системная клавиша могла бы запустить Яндекс Музыку — её в плане нет. */
    @Test
    fun foreignPlayerNeverUsesSystemKey() {
        assertEquals(
            listOf(MediaStartStep.SESSION_PLAY, MediaStartStep.SESSION_BUTTON),
            MediaStartPlan.steps(hasSession = true, hasBrowserService = false, hasButtonReceiver = false, globalKey = false)
        )
        assertEquals(
            emptyList<MediaStartStep>(),
            MediaStartPlan.steps(hasSession = false, hasBrowserService = false, hasButtonReceiver = false, globalKey = false)
        )
        assertEquals(false, MediaStartPlan.globalKeyAllowed("ru.kinopoisk"))
        assertEquals(true, MediaStartPlan.globalKeyAllowed("YandexMusicLite.KorenskoyR"))
        assertEquals(true, MediaStartPlan.globalKeyAllowed("com.android.bluetooth"))
    }

    /** StreamTube (media3 MediaSessionService): после клавиши в сессию — клавиша в сам сервис. */
    @Test
    fun media3ServiceButtonAfterSessionSteps() {
        assertEquals(
            listOf(MediaStartStep.SESSION_PLAY, MediaStartStep.SESSION_BUTTON, MediaStartStep.SERVICE_BUTTON),
            MediaStartPlan.steps(
                hasSession = true, hasBrowserService = false, hasButtonReceiver = false,
                globalKey = false, hasSessionService = true
            )
        )
        // Без живой сессии сервис не дёргаем (холодный старт media3 без экрана не обещан).
        assertEquals(
            emptyList<MediaStartStep>(),
            MediaStartPlan.steps(
                hasSession = false, hasBrowserService = false, hasButtonReceiver = false,
                globalKey = false, hasSessionService = true
            )
        )
        // ЯМ/BT — цепочка прежняя, сервисного шага нет.
        assertEquals(
            listOf(MediaStartStep.SESSION_PLAY, MediaStartStep.BROWSER_PLAY, MediaStartStep.MEDIA_BUTTON, MediaStartStep.AUDIO_KEY),
            MediaStartPlan.steps(
                hasSession = true, hasBrowserService = true, hasButtonReceiver = true, hasSessionService = true
            )
        )
    }

    /** Подтверждение для чужого плеера — только его собственная сессия, не залипшая чужая. */
    @Test
    fun foreignPlayerConfirmedOnlyByItsOwnSession() {
        val playing = android.media.session.PlaybackState.STATE_PLAYING
        val paused = android.media.session.PlaybackState.STATE_PAUSED
        assertEquals(false, MediaStartPlan.confirmed(globalKey = false, anyPlaying = true, targetState = paused))
        assertEquals(true, MediaStartPlan.confirmed(globalKey = false, anyPlaying = false, targetState = playing))
        // ЯМ/BT — как раньше: любой играющий.
        assertEquals(true, MediaStartPlan.confirmed(globalKey = true, anyPlaying = true, targetState = null))
        assertEquals(false, MediaStartPlan.confirmed(globalKey = true, anyPlaying = false, targetState = playing))
    }

    @Test
    fun usesPlayNotToggle() {
        // KEYCODE_MEDIA_PLAY = 126: повтор шага не ставит паузу (в отличие от PLAY_PAUSE = 85).
        assertEquals(126, MediaStartPlan.KEY_CODE)
    }
}
