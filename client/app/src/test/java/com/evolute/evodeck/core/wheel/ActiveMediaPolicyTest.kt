package com.evolute.evodeck.core.wheel

import android.media.session.PlaybackState
import com.evolute.evodeck.core.MusicPackages
import com.evolute.evodeck.core.wheel.ActiveMediaPolicy.Session
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Руль управляет активным потоком (StreamTube, Кинопоиск), а не поднимает ЯМ. */
class ActiveMediaPolicyTest {

    private val st = MusicPackages.STREAMTUBE
    private val ym = MusicPackages.YANDEX_MUSIC_LITE
    private val kp = "ru.kinopoisk"

    @Test
    fun playingStreamTubeWinsOverPausedYandex() {
        val list = listOf(
            Session(ym, PlaybackState.STATE_PAUSED),
            Session(st, PlaybackState.STATE_PLAYING)
        )
        assertEquals(1, ActiveMediaPolicy.playingIndex(list))
    }

    @Test
    fun bufferingCountsAsPlaying() {
        val list = listOf(Session(st, PlaybackState.STATE_BUFFERING))
        assertEquals(0, ActiveMediaPolicy.playingIndex(list))
    }

    @Test
    fun nothingPlaying() {
        val list = listOf(Session(st, PlaybackState.STATE_PAUSED), Session(ym, PlaybackState.STATE_STOPPED))
        assertEquals(-1, ActiveMediaPolicy.playingIndex(list))
    }

    @Test
    fun pausedLastPlayingStreamTubeIsResumedNotYandex() {
        val list = listOf(
            Session(ym, PlaybackState.STATE_PAUSED),
            Session(st, PlaybackState.STATE_PAUSED)
        )
        assertEquals(1, ActiveMediaPolicy.lastIndex(list, st))
    }

    @Test
    fun lastUnknownOrSessionGone() {
        val list = listOf(Session(ym, PlaybackState.STATE_PAUSED))
        assertEquals(-1, ActiveMediaPolicy.lastIndex(list, null))
        assertEquals(-1, ActiveMediaPolicy.lastIndex(list, ""))
        assertEquals(-1, ActiveMediaPolicy.lastIndex(list, st))
    }

    @Test
    fun deadSessionOfLastPlayerIsSkipped() {
        val list = listOf(
            Session(kp, PlaybackState.STATE_ERROR),
            Session(kp, null),
            Session(kp, PlaybackState.STATE_NONE)
        )
        assertEquals(-1, ActiveMediaPolicy.lastIndex(list, kp))
        val alive = list + Session(kp, PlaybackState.STATE_STOPPED)
        assertEquals(3, ActiveMediaPolicy.lastIndex(alive, kp))
    }

    @Test
    fun streamTubeIsSeekSkipOthersNot() {
        assertTrue(MusicPackages.prefersSeekSkip(st))
        assertFalse(MusicPackages.prefersSeekSkip(ym))
        assertFalse(MusicPackages.prefersSeekSkip(MusicPackages.YANDEX_MUSIC))
        assertFalse(MusicPackages.prefersSeekSkip(kp))
        assertFalse(MusicPackages.prefersSeekSkip(null))
        assertFalse(MusicPackages.isYandex(st))
    }

    /**
     * 2026-12-23: StreamTube звучит, а выше в списке системы сессия, залипшая в PLAYING (BT-приёмник
     * после потери фокуса). Пауза/перемотка должны уйти в заигравший последним StreamTube.
     */
    @Test
    fun freshestPlayingWinsOverStaleOne() {
        val bt = "com.android.bluetooth"
        val list = listOf(
            Session(bt, PlaybackState.STATE_PLAYING, startedAt = 1_000L),
            Session(ym, PlaybackState.STATE_PAUSED, startedAt = 5_000L),
            Session(st, PlaybackState.STATE_PLAYING, startedAt = 9_000L)
        )
        assertEquals(2, ActiveMediaPolicy.primaryIndex(list))
        // Остальные играющие тоже встают на паузу, стоящие не трогаем.
        assertEquals(listOf(0), ActiveMediaPolicy.otherPlaying(list, 2))
    }

    /** Фронта не видели (EvoDeck перезапущен) — как раньше, первая играющая по порядку системы. */
    @Test
    fun primaryFallsBackToSystemOrder() {
        val list = listOf(
            Session(ym, PlaybackState.STATE_PAUSED),
            Session(kp, PlaybackState.STATE_PLAYING),
            Session(st, PlaybackState.STATE_BUFFERING)
        )
        assertEquals(1, ActiveMediaPolicy.primaryIndex(list))
        assertEquals(-1, ActiveMediaPolicy.primaryIndex(list.take(1)))
        assertEquals(-1, ActiveMediaPolicy.primaryIndex(emptyList()))
    }

    /** Кинопоиск один играет — он и главный (следующая серия/пауза в нём, регрессии нет). */
    @Test
    fun kinopoiskAloneIsPrimary() {
        val list = listOf(
            Session(kp, PlaybackState.STATE_PLAYING, startedAt = 3_000L),
            Session(st, PlaybackState.STATE_PAUSED, startedAt = 2_000L),
            Session(ym, PlaybackState.STATE_PAUSED, startedAt = 1_000L)
        )
        assertEquals(0, ActiveMediaPolicy.primaryIndex(list))
        assertEquals(emptyList<Int>(), ActiveMediaPolicy.otherPlaying(list, 0))
    }

    @Test
    fun telecomIsNeverPrimary() {
        val list = listOf(Session("com.android.server.telecom", PlaybackState.STATE_PLAYING, 9_000L))
        assertEquals(-1, ActiveMediaPolicy.primaryIndex(list))
        assertEquals(emptyList<Int>(), ActiveMediaPolicy.otherPlaying(list, -1))
    }

    /** StreamTube на паузе и игравший последним — «играть» продолжает его, а не ЯМ. */
    @Test
    fun pausedStreamTubeResumedOverPausedYandex() {
        val list = listOf(
            Session(kp, PlaybackState.STATE_PAUSED),
            Session(st, PlaybackState.STATE_PAUSED),
            Session(ym, PlaybackState.STATE_PAUSED)
        )
        assertEquals(-1, ActiveMediaPolicy.primaryIndex(list))
        assertEquals(1, ActiveMediaPolicy.resumeIndex(list, st))
    }

    /** Процесс EvoDeck перезапущен, кто играл последним — неизвестно: берём паузу, а не ЯМ. */
    @Test
    fun resumesPausedSessionWhenLastIsUnknown() {
        val tube = "io.github.streamtube.android"
        val list = listOf(
            Session("com.android.bluetooth", PlaybackState.STATE_PAUSED),
            Session(tube, PlaybackState.STATE_PAUSED),
            Session("YandexMusicLite.KorenskoyR", PlaybackState.STATE_PAUSED)
        )
        assertEquals(1, ActiveMediaPolicy.resumeIndex(list, null))
        // Известный последний важнее порядка; его сессии нет — чужую не трогаем.
        assertEquals(2, ActiveMediaPolicy.resumeIndex(list, "YandexMusicLite.KorenskoyR"))
        assertEquals(-1, ActiveMediaPolicy.resumeIndex(list, "ru.kinopoisk"))
        assertEquals(-1, ActiveMediaPolicy.resumeIndex(list.take(1), null))
        assertEquals(-1, ActiveMediaPolicy.resumeIndex(listOf(Session(tube, PlaybackState.STATE_STOPPED)), null))
    }
}
