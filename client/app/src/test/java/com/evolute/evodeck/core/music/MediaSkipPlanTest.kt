package com.evolute.evodeck.core.music

import android.media.session.PlaybackState
import android.view.KeyEvent
import com.evolute.evodeck.core.MediaSkipMethod
import com.evolute.evodeck.core.MediaSkipPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Вперёд» не должен останавливать музыку (YandexMusicLite, 1.66). */
class MediaSkipPlanTest {

    @Test
    fun transportWhenSessionDeclaresSkip() {
        val actions = PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_PLAY_PAUSE
        assertEquals(MediaSkipMethod.TRANSPORT, MediaSkipPlan.method(actions, forward = true))
        assertEquals(MediaSkipMethod.MEDIA_BUTTON, MediaSkipPlan.method(actions, forward = false))
    }

    @Test
    fun mediaButtonWhenActionsUnknown() {
        assertEquals(MediaSkipMethod.MEDIA_BUTTON, MediaSkipPlan.method(0L, forward = true))
    }

    @Test
    fun seekOnlyForSeekPackagesWithoutQueue() {
        // StreamTube/media3, один ролик: NEXT нет, PREVIOUS («в начало») есть, перемотка есть.
        val single = PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_FAST_FORWARD or
            PlaybackState.ACTION_REWIND or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_PLAY_PAUSE
        assertEquals(MediaSkipMethod.SEEK, MediaSkipPlan.method(single, forward = true, seekFallback = true))
        assertEquals(MediaSkipMethod.SEEK, MediaSkipPlan.method(single, forward = false, seekFallback = true))
        // Без флага (ЯМ/Кинопоиск) — прежнее поведение.
        assertEquals(MediaSkipMethod.MEDIA_BUTTON, MediaSkipPlan.method(single, forward = true))
        assertEquals(MediaSkipMethod.TRANSPORT, MediaSkipPlan.method(single, forward = false))
        // Перемотка не заявлена — медиа-кнопка, как раньше.
        assertEquals(MediaSkipMethod.MEDIA_BUTTON, MediaSkipPlan.method(0L, forward = true, seekFallback = true))
    }

    /**
     * 2026-12-23: StreamTube 0.3.6 заявляет SKIP_TO_NEXT от своей очереди похожих / live-HLS
     * (`actions=0x6ffefd`: SKIP_*, FF, REW, без SEEK_TO) — руль всё равно перематывает.
     */
    @Test
    fun streamTubeSeeksEvenWithQueue() {
        val st = 0x6ffefdL
        assertTrue(st and PlaybackState.ACTION_SKIP_TO_NEXT != 0L)
        assertEquals(0L, st and PlaybackState.ACTION_SEEK_TO)
        assertEquals(MediaSkipMethod.SEEK, MediaSkipPlan.method(st, forward = true, seekFallback = true))
        assertEquals(MediaSkipMethod.SEEK, MediaSkipPlan.method(st, forward = false, seekFallback = true))
        // SEEK_TO нет — fastForward()/rewind() плеера.
        assertTrue(MediaSkipPlan.seekViaTransport(st, forward = true))
        assertTrue(MediaSkipPlan.seekViaTransport(st, forward = false))
        // Во время ролика с SEEK_TO — свой шаг ±15 с через seekTo.
        val playing = st or PlaybackState.ACTION_SEEK_TO
        assertEquals(MediaSkipMethod.SEEK, MediaSkipPlan.method(playing, forward = true, seekFallback = true))
        assertFalse(MediaSkipPlan.seekViaTransport(playing, forward = false))
    }

    /** Кинопоиск (media3, `actions=0x6ffffd`): «вперёд» = skipToNext — следующая серия, не перемотка. */
    @Test
    fun kinopoiskNextEpisodeUnchanged() {
        val kp = 0x6ffffdL
        assertEquals(MediaSkipMethod.TRANSPORT, MediaSkipPlan.method(kp, forward = true))
        assertEquals(MediaSkipMethod.TRANSPORT, MediaSkipPlan.method(kp, forward = false))
        // ЯМ Lite (`0x6ffffb`) — тоже transport.
        assertEquals(MediaSkipMethod.TRANSPORT, MediaSkipPlan.method(0x6ffffbL, forward = true))
    }

    @Test
    fun seekKeysAreFastForwardAndRewind() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, MediaSkipPlan.seekKey(forward = true))
        assertEquals(KeyEvent.KEYCODE_MEDIA_REWIND, MediaSkipPlan.seekKey(forward = false))
    }

    @Test
    fun seekAppliedDetectsIgnoredSeek() {
        // Перемотка проигнорирована: позиция там, где была бы без неё.
        assertFalse(MediaSkipPlan.seekApplied(60_000L, 60_100L, forward = true, durationMs = 0L))
        assertFalse(MediaSkipPlan.seekApplied(60_000L, 59_900L, forward = false, durationMs = 600_000L))
        // Сработала: +15 с / −5 с (rewind media3).
        assertTrue(MediaSkipPlan.seekApplied(60_000L, 75_000L, forward = true, durationMs = 0L))
        assertTrue(MediaSkipPlan.seekApplied(60_000L, 55_000L, forward = false, durationMs = 0L))
        // Упор в начало/конец — обход не нужен.
        assertTrue(MediaSkipPlan.seekApplied(1_000L, 1_000L, forward = false, durationMs = 0L))
        assertTrue(MediaSkipPlan.seekApplied(99_000L, 99_000L, forward = true, durationMs = 100_000L))
    }

    @Test
    fun seekTransportOrSeekTo() {
        assertTrue(MediaSkipPlan.seekViaTransport(PlaybackState.ACTION_FAST_FORWARD, forward = true))
        assertFalse(MediaSkipPlan.seekViaTransport(PlaybackState.ACTION_FAST_FORWARD, forward = false))
        assertFalse(MediaSkipPlan.seekViaTransport(PlaybackState.ACTION_SEEK_TO, forward = true))
        // media3 заявляет всё сразу: rewind() там — 5 с, поэтому шаг ±15 с считаем сами.
        val media3 = PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
        assertFalse(MediaSkipPlan.seekViaTransport(media3, forward = true))
        assertFalse(MediaSkipPlan.seekViaTransport(media3, forward = false))
    }

    @Test
    fun seekTargetClamped() {
        val step = MediaSkipPlan.SEEK_STEP_MS
        assertEquals(60_000L + step, MediaSkipPlan.seekTarget(60_000L, 0L, forward = true))
        assertEquals(0L, MediaSkipPlan.seekTarget(5_000L, 100_000L, forward = false))
        assertEquals(100_000L, MediaSkipPlan.seekTarget(95_000L, 100_000L, forward = true))
        assertEquals(60_000L - step, MediaSkipPlan.seekTarget(60_000L, 100_000L, forward = false))
    }

    @Test
    fun keyIsNextOrPreviousNeverPlayPause() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, MediaSkipPlan.keyCode(forward = true))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS, MediaSkipPlan.keyCode(forward = false))
    }

    /** M11: плеер встал из-за звонка — сторож переключения молчит (продолжит CallResume). */
    @Test
    fun skipGuardSilentDuringCall() {
        for (s in listOf(null, PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED)) {
            assertFalse(MediaSkipPlan.shouldResume(true, s, inCall = true))
            assertTrue(MediaSkipPlan.shouldResume(true, s, inCall = false))
        }
    }

    @Test
    fun resumeOnlyIfWasPlayingAndNowStopped() {
        assertTrue(MediaSkipPlan.shouldResume(true, PlaybackState.STATE_PAUSED))
        assertTrue(MediaSkipPlan.shouldResume(true, PlaybackState.STATE_STOPPED))
        assertTrue(MediaSkipPlan.shouldResume(true, null))
        assertFalse(MediaSkipPlan.shouldResume(false, PlaybackState.STATE_PAUSED))
        assertFalse(MediaSkipPlan.shouldResume(true, PlaybackState.STATE_PLAYING))
        assertFalse(MediaSkipPlan.shouldResume(true, PlaybackState.STATE_BUFFERING))
        assertFalse(MediaSkipPlan.shouldResume(true, PlaybackState.STATE_SKIPPING_TO_NEXT))
        assertFalse(MediaSkipPlan.shouldResume(true, PlaybackState.STATE_CONNECTING))
    }
}
