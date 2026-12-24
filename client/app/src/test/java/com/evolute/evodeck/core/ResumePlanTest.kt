package com.evolute.evodeck.core

import android.media.session.PlaybackState
import com.evolute.evodeck.core.ResumePlan.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Продолжение плеера после звонка: Кинопоиск отвечает не сразу, молчит, пропал; чужое не перебиваем. */
class ResumePlanTest {

    private val kp = "ru.kinopoisk"
    private val ym = MusicPackages.YANDEX_MUSIC_LITE
    private val paused = PlaybackState.STATE_PAUSED
    private val buffering = PlaybackState.STATE_BUFFERING

    /** Прогон как в CallResume: первая проверка через 1,5 с, дальше раз в 2,5 с. */
    private fun run(pkg: String, player: (sent: Int, ms: Long) -> Triple<String?, Boolean, Int?>): List<Step> {
        val plan = ResumePlan(pkg)
        val out = ArrayList<Step>()
        var t = 1_500L
        while (true) {
            val (playing, has, state) = player(out.count { it == Step.PLAY || it == Step.BUTTON }, t)
            out += plan.next(playing, has, state, t)
            if (out.last() in setOf(Step.DONE, Step.CANCEL, Step.GIVE_UP)) return out
            t += 2_500L
            assertTrue("план не заканчивается: $out", t < 60_000L)
        }
    }

    @Test
    fun kinopoiskThatAnswersLateIsNotSpammed() {
        // Принял play(), 6 с грузит видео, потом играет.
        val steps = run(kp) { sent, ms ->
            when {
                sent == 0 -> Triple(null, true, paused)
                ms < 9_000 -> Triple(null, true, buffering)
                else -> Triple(kp, true, PlaybackState.STATE_PLAYING)
            }
        }
        assertEquals(listOf(Step.PLAY, Step.WAIT, Step.WAIT, Step.DONE), steps)
    }

    @Test
    fun silentKinopoiskGetsButtonThenItsOwnStarterThenStops() {
        val steps = run(kp) { _, _ -> Triple(null, true, paused) }
        assertEquals(listOf(Step.PLAY, Step.PLAY, Step.BUTTON, Step.STARTER), steps.take(4))
        assertEquals(1, steps.count { it == Step.STARTER })
        assertEquals(3, steps.count { it == Step.PLAY || it == Step.BUTTON })
        assertEquals(Step.GIVE_UP, steps.last())
    }

    @Test
    fun sessionThatAppearsLaterIsAwaited() {
        val steps = run(kp) { sent, ms ->
            when {
                ms < 6_000 -> Triple(null, false, null)
                sent == 0 -> Triple(null, true, paused)
                else -> Triple(kp, true, PlaybackState.STATE_PLAYING)
            }
        }
        assertEquals(listOf(Step.WAIT, Step.WAIT, Step.PLAY, Step.DONE), steps)
    }

    @Test
    fun onlyKinopoiskMayBeStarted() {
        assertTrue(Step.STARTER in run(kp) { _, _ -> Triple(null, false, null) })
        val other = run(ym) { _, _ -> Triple(null, false, null) }
        assertFalse(Step.STARTER in other)
        assertEquals(Step.GIVE_UP, other.last())
        assertFalse(Step.STARTER in run(ym) { _, _ -> Triple(null, true, paused) })
    }

    /** Пользователь включил другое или заиграл телефон по BT — не перебиваем. */
    @Test
    fun anotherPlayerCancels() {
        assertEquals(listOf(Step.PLAY, Step.CANCEL), run(kp) { sent, _ -> Triple(if (sent == 0) null else ym, true, paused) })
        assertEquals(listOf(Step.CANCEL), run(ym) { _, _ -> Triple("com.android.bluetooth", true, paused) })
    }
}
