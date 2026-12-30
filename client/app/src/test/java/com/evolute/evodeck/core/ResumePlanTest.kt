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
    private val car = "app.yamusic.car"
    private val paused = PlaybackState.STATE_PAUSED
    private val buffering = PlaybackState.STATE_BUFFERING

    private val COMMANDS = setOf(Step.PLAY, Step.RESET, Step.BUTTON, Step.STARTER)

    /** Прогон как в CallResume: первая проверка через 1,5 с, дальше раз в 2,5 с. */
    private fun run(pkg: String, player: (sent: Int, ms: Long) -> Triple<String?, Boolean, Int?>): List<Step> {
        val plan = ResumePlan(pkg)
        val out = ArrayList<Step>()
        var t = 1_500L
        while (true) {
            val (playing, has, state) = player(out.count { it in COMMANDS }, t)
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

    /** Прогон с позицией: [position] получает мс с начала; возвращает шаги и время последнего. */
    private fun runPos(pkg: String, state: Int?, position: (ms: Long) -> Long?): Pair<List<Step>, Long> {
        val plan = ResumePlan(pkg)
        val out = ArrayList<Step>()
        var t = 1_500L
        while (true) {
            out += plan.next(null, true, state, t, position(t))
            if (out.last() in setOf(Step.DONE, Step.CANCEL, Step.GIVE_UP)) return out to t
            t += 2_500L
            assertTrue("план не заканчивается: $out", t < 60_000L)
        }
    }

    /** state=3 на первой же проверке — как в журналах до 29.12: ни одной команды. */
    @Test
    fun playingStateIsDoneAtOnce() {
        for (pkg in listOf(ym, car, kp)) {
            assertEquals(listOf(Step.DONE), run(pkg) { _, _ -> Triple(pkg, true, PlaybackState.STATE_PLAYING) })
        }
    }

    /** 29.12.2026: Я.Музыка Car глуха ко всему — каждый способ один раз и конец раньше 20 с. */
    @Test
    fun silentCarMusicTriesEveryWayOnceThenGivesUpEarly() {
        val (steps, at) = runPos(car, paused) { 42_000L }
        assertEquals(listOf(Step.PLAY, Step.RESET, Step.BUTTON, Step.STARTER, Step.WAIT, Step.GIVE_UP), steps)
        assertTrue("сдались через $at мс", at < 15_000L)
    }

    @Test
    fun carMusicThatNeedsResetPlaysOnSecondTry() {
        val steps = run(car) { sent, _ ->
            if (sent < 2) Triple(null, true, paused) else Triple(car, true, PlaybackState.STATE_PLAYING)
        }
        assertEquals(listOf(Step.PLAY, Step.RESET, Step.DONE), steps)
    }

    /** state=2, но позиция идёт: музыка есть — команд больше не шлём и GIVE_UP не пишем. */
    @Test
    fun pausedStateWithRunningPositionIsDone() {
        assertEquals(listOf(Step.PLAY, Step.WAIT, Step.DONE), runPos(car, paused) { 42_000L + it }.first)
        assertEquals(listOf(Step.PLAY, Step.WAIT, Step.DONE), runPos(ym, paused) { 42_000L + it }.first)
    }

    /** Один скачок позиции (перемотка, загрузка трека) или её отсутствие — не «играет». */
    @Test
    fun singleJumpOrUnknownPositionIsNotPlaying() {
        val once = runPos(car, paused) { if (it < 4_000L) 10_000L else 12_500L }.first
        assertFalse(Step.DONE in once)
        assertEquals(Step.GIVE_UP, once.last())
        assertEquals(Step.GIVE_UP, runPos(car, paused) { if (it < 4_000L) 90_000L else 0L }.first.last())
        assertEquals(Step.GIVE_UP, runPos(car, paused) { null }.first.last())
        assertEquals(Step.GIVE_UP, runPos(car, PlaybackState.STATE_STOPPED) { 42_000L + it }.first.last())
    }

    /** Остальным плеерам pause()+play() не шлём, порядок попыток прежний. */
    @Test
    fun otherPlayersKeepTheirOrder() {
        val lite = run(ym) { _, _ -> Triple(null, true, paused) }
        assertEquals(listOf(Step.PLAY, Step.PLAY, Step.BUTTON, Step.WAIT, Step.GIVE_UP), lite)
        val kino = run(kp) { _, _ -> Triple(null, true, paused) }
        assertEquals(listOf(Step.PLAY, Step.PLAY, Step.BUTTON, Step.STARTER, Step.WAIT, Step.GIVE_UP), kino)
    }

    /** Загрузка посреди попыток их не расходует: долгий старт не обрывается ранним GIVE_UP. */
    @Test
    fun loadingAfterLastCommandIsAwaited() {
        val steps = run(car) { sent, ms ->
            when {
                sent < 4 -> Triple(null, true, paused)
                ms < 17_000L -> Triple(null, true, buffering)
                else -> Triple(car, true, PlaybackState.STATE_PLAYING)
            }
        }
        assertEquals(Step.DONE, steps.last())
        assertEquals(4, steps.count { it in COMMANDS })
    }
}
