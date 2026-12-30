package com.evolute.evodeck.core.voice.own

import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import com.evolute.evodeck.core.MediaMonitor
import com.evolute.evodeck.core.MediaStarter
import com.evolute.evodeck.core.MusicPackages
import com.evolute.evodeck.core.VolumeBridge
import com.evolute.evodeck.core.assist.AssistLaunch
import com.evolute.evodeck.core.wheel.WheelMedia

/** Что сейчас в сессии плеера. По разнице «до» и «после» видно, сработала ли команда. */
data class Track(val playing: Boolean, val title: String, val artist: String) {
    val name: String get() = listOf(artist, title).filter { it.isNotBlank() }.joinToString(" — ")

    companion object {
        /** Заиграло новое: другой трек или тот же, но до команды он не играл. */
        fun started(before: Track?, now: Track?): Boolean =
            now != null && now.playing && (before == null || !before.playing || now.title != before.title || now.artist != before.artist)
    }
}

/**
 * Музыка в выбранном приложении: сначала медиасессия (`playFromSearch`), не сыграла — его же экран поиска через Accessibility. «Готово»
 * говорим, только когда сессия заиграла; иначе — на чём остановились.
 */
class VoiceMusic(
    private val app: Context, private val navi: VoiceNavi, private val stop: () -> Boolean,
    /** Играло ли что-то до нажатия 231: пока мы слушали, плеер молчал. */
    private val before: Map<String, Track>, private val log: (String) -> Unit
) {
    companion object {
        private const val SESSION_MS = 4_000L
        private const val SCREEN_MS = 7_000L
        private const val START_MS = 10_000L

        fun track(c: MediaController): Track = runCatching {
            val m = c.metadata
            Track(
                c.playbackState?.state == PlaybackState.STATE_PLAYING,
                m?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty(), m?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
            )
        }.getOrDefault(Track(false, "", ""))

        fun snapshot(ctx: Context): Map<String, Track> =
            MediaMonitor.controllers(ctx).associate { it.packageName to track(it) }
    }

    private fun session(pkg: String): MediaController? = MediaMonitor.controllers(app).firstOrNull { it.packageName == pkg }

    private fun waitPlaying(pkg: String, was: Track?, ms: Long): Track? {
        val until = SystemClock.elapsedRealtime() + ms
        while (!stop() && SystemClock.elapsedRealtime() < until) {
            session(pkg)?.let(::track)?.let { if (Track.started(was, it)) return it }
            SystemClock.sleep(250)
        }
        return null
    }

    fun play(a: VoiceAction.Music, setting: String): Outcome {
        val pkg = OwnVoiceSettings.musicPackage(setting, a.inNavi, OwnVoiceStore.yandexPackage(app))
        val name = OwnVoiceStore.musicLabel(app, if (MusicPackages.isYandex(pkg)) OwnVoiceSettings.MUSIC_YANDEX else if (pkg == VoiceNavi.PKG) OwnVoiceSettings.MUSIC_NAVI else pkg)
        if (!MediaStarter.isInstalled(app, pkg)) return Outcome(false, "$name: приложение не установлено")
        if (pkg == VoiceNavi.PKG) return inNavigator(a.query)
        return when (a.query) {
            "" -> start(pkg, name)
            CommandBook.MY_WAVE -> onScreen(pkg, name, a.query, type = false)
            else -> bySession(pkg, name, a.query) ?: onScreen(pkg, name, a.query, type = true)
        }
    }

    private fun start(pkg: String, name: String): Outcome {
        MediaStarter.play(app, pkg)
        // Играло и до нас — после паузы на время записи продолжит само: ждём просто «играет».
        val t = waitPlaying(pkg, null, START_MS)
        return when {
            t != null -> Outcome(true, "$name: играет", "$pkg играет")
            !MediaMonitor.hasAccess(app) -> Outcome(true, "$name: включаю", "$pkg: команда ушла, проверить нельзя — нет доступа к уведомлениям")
            else -> Outcome(false, "$name не заиграла. Откройте приложение", "$pkg не заиграл за ${START_MS / 1000} с")
        }
    }

    private fun bySession(pkg: String, name: String, query: String): Outcome? {
        val c = session(pkg) ?: return null
        val actions = c.playbackState?.actions ?: 0L
        if (actions and PlaybackState.ACTION_PLAY_FROM_SEARCH == 0L) return null
        val was = before[pkg]?.copy(playing = true)
        if (runCatching { c.transportControls.playFromSearch(query, Bundle()) }.isFailure) return null
        val t = waitPlaying(pkg, was, SESSION_MS)
        if (t == null) {
            log("музыка: сессия $pkg поиск не выполнила — ищу через экран")
            return null
        }
        return Outcome(true, "$name: ${t.name.ifBlank { query }}", "$pkg: поиск через медиасессию, трек сменился")
    }

    /** [type] — вписать запрос в поиск; иначе нажать надпись на главном экране («Моя волна»). */
    private fun onScreen(pkg: String, name: String, query: String, type: Boolean): Outcome {
        val launch = if (type && MusicPackages.isYandex(pkg)) AssistLaunch.musicSearch(app).let { if (it.ok) null else it.detail } else openApp(pkg)
        launch?.let { return Outcome(false, "$name не открылась", "$pkg не открылся: $it") }
        if (!ScreenHand.ready) return Outcome(false, "$name открыта, дальше не могу: ${ScreenHand.NO_ACCESS}")
        val hand = ScreenHand(pkg, stop)
        if (!hand.shown(SCREEN_MS)) return Outcome(false, "$name не появилась на экране", "$pkg не появился на экране")
        if (type) {
            if (!MusicPackages.isYandex(pkg)) hand.wait(2_000L) { root ->
                hand.nodes(root).firstOrNull { ScreenPick.isSearchButton(it.viewIdResourceName, it.contentDescription?.toString() ?: it.text?.toString()) }
                    ?.let { if (hand.click(it)) true else null }
            }
            if (!hand.search(query, SCREEN_MS)) {
                return if (stop()) Outcome(false, "Отменено") else Outcome(false, "$name открыта, но поля поиска я не нашёл", "$pkg: поле поиска не найдено")
            }
        }
        val was = session(pkg)?.let(::track)
        // Само поле тоже показывает запрос, а нажимать надо найденное.
        val hit = hand.wait(SCREEN_MS) { root ->
            hand.nodes(root).firstOrNull { !it.isEditable && ScreenPick.matches(hand.label(it), query) }?.let { if (hand.click(it)) true else null }
        } == true
        if (stop()) return Outcome(false, "Отменено")
        val t = if (hit) waitPlaying(pkg, was, SCREEN_MS) else null
        return when {
            t != null -> Outcome(true, "$name: ${t.name.ifBlank { query }}", "$pkg: найдено на экране и заиграло")
            type -> Outcome(true, "$name: нашла «$query»\nВыберите на экране", "$pkg: запрос вписан, ${if (hit) "строка нажата, но трек не сменился" else "подходящей строки нет"} — выбирает водитель")
            hit -> Outcome(false, "$name: «$query» нажата, но музыка не заиграла", "$pkg: надпись нажата, трек не сменился")
            else -> Outcome(false, "$name открыта, нажмите «$query»", "$pkg: надписи на экране нет")
        }
    }

    private fun openApp(pkg: String): String? {
        val i = app.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return "нет экрана запуска"
        return runCatching { app.startActivity(i) }.exceptionOrNull()?.javaClass?.simpleName
    }

    private fun inNavigator(query: String): Outcome {
        val name = "Навигатор"
        val asked = query.ifEmpty { "музыку" }
        val c = session(VoiceNavi.PKG)
        if (c != null) {
            if (query.isNotEmpty() && query != CommandBook.MY_WAVE) bySession(VoiceNavi.PKG, name, query)?.let { return it }
            else if (query.isEmpty()) {
                runCatching { c.transportControls.play() }
                if (waitPlaying(VoiceNavi.PKG, null, SESSION_MS) != null) return Outcome(true, "$name: музыка играет", "сессия Навигатора играет")
            }
        }
        val was = session(VoiceNavi.PKG)?.let(::track)
        navi.askAlice("включи $asked")?.let { return Outcome(false, "Навигатор не открылся ($it)") }
        waitPlaying(VoiceNavi.PKG, was, SCREEN_MS)?.let { return Outcome(true, "$name: ${it.name.ifBlank { asked }}", "Навигатор заиграл по ссылке ask_alice") }
        if (stop()) return Outcome(false, "Отменено")
        log("музыка: по ссылке ask_alice Навигатор не заиграл — ищу кнопку музыки")
        val pressed = navi.pressMusic()
        val t = if (pressed) waitPlaying(VoiceNavi.PKG, was, SESSION_MS) else null
        return when {
            t != null -> Outcome(true, "$name: музыка играет", "кнопка музыки нажата, Навигатор заиграл")
            pressed -> Outcome(true, "$name: музыка открыта\nВыберите на экране", "кнопка музыки нажата, не заиграло — выбирает водитель")
            else -> Outcome(false, "Навигатор открыт, но музыку не включил", "ни ссылка ask_alice, ни кнопка музыки не сработали")
        }
    }

    // ------------------------------------------------------------------ управление

    /** [release] — вернуть звук плееру. Пауза — до этого: иначе он успеет продолжить. */
    fun control(what: VoiceAction.Media, release: () -> Unit): Outcome {
        if (what == VoiceAction.Media.PAUSE) {
            WheelMedia.pause(app)
            release()
            SystemClock.sleep(900)
            // Плеер мог продолжить сам, когда ему вернули звук.
            if (MediaMonitor.playingPackage(app) != null) {
                WheelMedia.pause(app)
                SystemClock.sleep(900)
            }
            val still = MediaMonitor.playingPackage(app)
            return if (still == null) Outcome(true, "Пауза") else Outcome(false, "Плеер не остановился", "$still всё ещё играет")
        }
        release()
        return when (what) {
            VoiceAction.Media.NEXT -> Outcome(true, "Следующий трек", WheelMedia.next(app))
            VoiceAction.Media.PREVIOUS -> Outcome(true, "Предыдущий трек", WheelMedia.previous(app))
            VoiceAction.Media.LOUDER, VoiceAction.Media.QUIETER -> {
                val up = what == VoiceAction.Media.LOUDER
                // Один шаг почти не слышен.
                repeat(VOLUME_STEPS) {
                    VolumeBridge.mediaStepAsync(app, up)
                    SystemClock.sleep(60)
                }
                Outcome(true, if (up) "Громче" else "Тише", "громкость ${if (up) "+" else "−"}$VOLUME_STEPS")
            }
            else -> {
                // Если плеер играл до нажатия, он уже продолжает сам.
                SystemClock.sleep(900)
                val now = MediaMonitor.playingPackage(app)
                if (now != null) Outcome(true, "Играет", "$now уже играет") else Outcome(true, "Продолжаю", WheelMedia.resume(app))
            }
        }
    }
}

private const val VOLUME_STEPS = 2
