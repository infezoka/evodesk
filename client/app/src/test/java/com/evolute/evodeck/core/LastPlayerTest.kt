package com.evolute.evodeck.core

import android.media.session.PlaybackState
import com.evolute.evodeck.core.LastPlayer.Saved
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Последний игравший» переживает перезапуск процесса и не подменяется Яндекс Музыкой. */
class LastPlayerTest {

    private val now = 1_797_967_617_000L
    private val kp = "ru.kinopoisk"
    private val ym = MusicPackages.YANDEX_MUSIC_LITE
    private val tube = MusicPackages.STREAMTUBE

    @Test
    fun onlyFreshRecordIsUsed() {
        assertEquals(kp, LastPlayer.fresh(Saved(kp, now - 3_600_000L), now))
        assertNull("вчерашний", LastPlayer.fresh(Saved(kp, now - LastPlayer.FRESH_MS - 1), now))
        assertNull("часы перевели назад", LastPlayer.fresh(Saved(kp, now + 60_000L), now))
        assertNull("после загрузки часы на 1970", LastPlayer.fresh(Saved(kp, 5_000L), 10_000L))
        assertNull(LastPlayer.fresh(null, now))
    }

    @Test
    fun savesOnChangeAndOncePerMinute() {
        assertTrue(LastPlayer.shouldSave(null, kp, now))
        assertFalse(LastPlayer.shouldSave(Saved(kp, now - 10_000L), kp, now))
        assertTrue(LastPlayer.shouldSave(Saved(kp, now - LastPlayer.SAVE_EVERY_MS), kp, now))
        assertTrue(LastPlayer.shouldSave(Saved(ym, now - 1_000L), kp, now))
        assertFalse("1970", LastPlayer.shouldSave(null, kp, 10_000L))
        assertFalse(LastPlayer.shouldSave(null, "com.android.server.telecom", now))
    }

    @Test
    fun pausedYandexDoesNotReplaceLastPlayer() {
        val list = listOf(
            MediaPick.Session(ym, PlaybackState.STATE_PAUSED, true),
            MediaPick.Session(tube, PlaybackState.STATE_PAUSED, false)
        )
        assertEquals(1, MediaPick.index(list, tube))
        assertEquals("неизвестно — как раньше", 0, MediaPick.index(list, null))
        assertEquals("сессии нет — как раньше", 0, MediaPick.index(list, kp))
        assertEquals("играющий важнее", 0, MediaPick.index(
            listOf(MediaPick.Session(ym, PlaybackState.STATE_PLAYING, true), list[1]), tube
        ))
        assertEquals("мёртвую сессию не берём", 0, MediaPick.index(
            listOf(list[0], MediaPick.Session(tube, PlaybackState.STATE_ERROR, false)), tube
        ))
        assertEquals(-1, MediaPick.index(emptyList(), tube))
    }
}
