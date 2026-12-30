package com.evolute.evodeck.core

import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

/** Чем переключать трек в конкретной сессии. */
enum class MediaSkipMethod {
    /** `TransportControls.skipToNext/skipToPrevious` — сессия заявила действие. */
    TRANSPORT,
    /** `MediaController.dispatchMediaButtonEvent(KEYCODE_MEDIA_NEXT/PREVIOUS)` в саму сессию. */
    MEDIA_BUTTON,
    /**
     * Перемотка ±шаг вместо смены трека: видеоплеер без очереди (StreamTube, media3 с
     * одним MediaItem — у сессии нет ACTION_SKIP_TO_NEXT, а NEXT-кнопку media3 молча
     * игнорирует). `seekTo(позиция ± шаг)`; `fastForward()/rewind()` — только если seekTo не заявлен.
     */
    SEEK
}

/**
 * Чистая часть переключения трека (JVM-тесты).
 *
 * Жалоба 1.66: «вперёд» у YandexMusicLite останавливает музыку. Плеер на
 * переключении уходит в PAUSED/STOPPED и сам не продолжает (а при холодном пути
 * поверх skip ещё бежала цепочка [MediaStarter] с PLAY-ключами в receiver).
 * Поэтому: skip — только NEXT/PREV в саму сессию, без PLAY-цепочки, если музыка
 * уже играет; после skip — сторож, который возвращает play(), если играло, а
 * после переключения встало на паузу.
 */
object MediaSkipPlan {
    /** Через сколько проверять, не встал ли плеер после skip (буферизация — не пауза). */
    val RESUME_CHECKS_MS: List<Long> = listOf(2_000L, 5_000L)

    /** Шаг перемотки для [MediaSkipMethod.SEEK], одинаковый в обе стороны. */
    const val SEEK_STEP_MS = 15_000L

    /**
     * @param seekFallback пакет — видеоплеер, где «вперёд/назад» с руля = перемотка
     *   ([MusicPackages.prefersSeekSkip]): перемотка, если плеер её заявил, **даже при
     *   SKIP_TO_NEXT**. У StreamTube 0.3.6 SKIP_TO_NEXT появляется от его собственной очереди
     *   похожих роликов (ForwardingPlayer «queuePlayer» добавляет COMMAND_SEEK_TO_NEXT) или у
     *   live-HLS (seekToNext = к краю эфира) — skipToNext() там то включал случайный ролик, то
     *   ничего не делал. Для остальных (ЯМ, Кинопоиск, BT) поведение прежнее: TRANSPORT, если
     *   действие заявлено, иначе медиа-кнопка в сессию (Кинопоиск: «вперёд» = следующая серия).
     */
    fun method(actions: Long, forward: Boolean, seekFallback: Boolean = false): MediaSkipMethod {
        if (seekFallback) {
            val seekBits = PlaybackState.ACTION_SEEK_TO or
                (if (forward) PlaybackState.ACTION_FAST_FORWARD else PlaybackState.ACTION_REWIND)
            if (actions and seekBits != 0L) return MediaSkipMethod.SEEK
        }
        val bit = if (forward) PlaybackState.ACTION_SKIP_TO_NEXT else PlaybackState.ACTION_SKIP_TO_PREVIOUS
        return if (actions and bit != 0L) MediaSkipMethod.TRANSPORT else MediaSkipMethod.MEDIA_BUTTON
    }

    /**
     * Через fastForward/rewind — только когда seekTo не заявлен. Шаг у них свой у каждого плеера: в
     * media3 по умолчанию вперёд 15 с, а назад 5 с, и «±15» с руля не получалось бы.
     */
    fun seekViaTransport(actions: Long, forward: Boolean): Boolean {
        if (actions and PlaybackState.ACTION_SEEK_TO != 0L) return false
        val bit = if (forward) PlaybackState.ACTION_FAST_FORWARD else PlaybackState.ACTION_REWIND
        return actions and bit != 0L
    }

    /** Позиция для seekTo: ± [SEEK_STEP_MS], в пределах [0, duration] (0 — длительность неизвестна). */
    fun seekTarget(positionMs: Long, durationMs: Long, forward: Boolean): Long {
        val raw = positionMs.coerceAtLeast(0L) + if (forward) SEEK_STEP_MS else -SEEK_STEP_MS
        val low = raw.coerceAtLeast(0L)
        return if (durationMs > 0L) low.coerceAtMost(durationMs) else low
    }

    fun keyCode(forward: Boolean): Int =
        if (forward) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS

    /** Клавиша перемотки для обхода (media3: seekForward/seekBack с шагом плеера). */
    fun seekKey(forward: Boolean): Int =
        if (forward) KeyEvent.KEYCODE_MEDIA_FAST_FORWARD else KeyEvent.KEYCODE_MEDIA_REWIND

    /** Через сколько проверять, сдвинулась ли позиция после перемотки. */
    const val SEEK_CHECK_MS = 900L

    /** Порог «перемотка случилась»: меньше любого шага плеера (media3 назад — 5 с). */
    const val SEEK_MIN_SHIFT_MS = 2_500L

    /**
     * Сработала ли перемотка. [expectedMs] — где была бы позиция без неё, [actualMs] — где она есть.
     * Упор в начало/конец ролика считаем успехом: двигаться некуда, обход не нужен.
     */
    fun seekApplied(expectedMs: Long, actualMs: Long, forward: Boolean, durationMs: Long): Boolean {
        if (!forward && expectedMs < SEEK_MIN_SHIFT_MS) return true
        if (forward && durationMs > 0L && expectedMs > durationMs - SEEK_MIN_SHIFT_MS) return true
        val shift = if (forward) actualMs - expectedMs else expectedMs - actualMs
        return shift >= SEEK_MIN_SHIFT_MS
    }

    /**
     * Нужно ли вернуть play(): до skip играло, а теперь пауза/стоп/нет состояния.
     * BUFFERING/CONNECTING/SKIPPING_* — плеер ещё грузит следующий трек, не трогаем.
     * [inCall] — плеер встал из-за звонка: после него продолжит [CallResume].
     */
    fun shouldResume(wasPlaying: Boolean, stateAfter: Int?, inCall: Boolean = false): Boolean =
        wasPlaying && !inCall && when (stateAfter) {
            null, PlaybackState.STATE_NONE, PlaybackState.STATE_PAUSED,
            PlaybackState.STATE_STOPPED -> true
            else -> false
        }
}

/** Чем ставить сессию на паузу, по порядку. */
enum class MediaPauseStep {
    /** `TransportControls.pause()` нашим `MediaController`. */
    TRANSPORT,
    /** `ACTION_MEDIA_BUTTON` PAUSE в `MediaSessionService` media3 плеера ([MediaStarter.serviceKey]). */
    SERVICE_BUTTON,
    /** `dispatchMediaButtonEvent(KEYCODE_MEDIA_PAUSE)` в саму сессию. */
    SESSION_BUTTON,
    /** Системная клавиша PAUSE: ничего не запускает, в худшем случае уйдёт в уже стоящий плеер. */
    AUDIO_KEY
}

/**
 * Пауза с проверкой (JVM-тесты). Жалоба 2026-12-23: StreamTube 0.3.6 играл, руль писал «Играть /
 * пауза», а AudioTrack StreamTube не вставал (logcat: ни pause(), ни смены фокуса до прихода
 * Кинопоиска). Поэтому после каждого шага через [CHECK_MS] смотрим состояние сессии и, если она
 * всё ещё играет, пробуем следующий канал. Пакет, у которого сработал не первый шаг, запоминается
 * как «глухой к transport» ([MediaSkip.markDeaf]) — дальше сразу кнопкой.
 */
object MediaPausePlan {
    const val CHECK_MS = 800L

    fun steps(hasService: Boolean, transportDeaf: Boolean): List<MediaPauseStep> = buildList {
        if (!transportDeaf) add(MediaPauseStep.TRANSPORT)
        if (hasService) add(MediaPauseStep.SERVICE_BUTTON)
        add(MediaPauseStep.SESSION_BUTTON)
        add(MediaPauseStep.AUDIO_KEY)
        // «Глухой» пакет мог снова начать слушать transport — пробуем его последним из «своих».
        if (transportDeaf) add(size - 1, MediaPauseStep.TRANSPORT)
    }

    /** Сессия ещё играет — нужен следующий шаг. */
    fun stillPlaying(state: Int?): Boolean =
        state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

    /** Запомнить пакет глухим: transport был первым шагом и не помог, а другой канал — да. */
    fun markDeafAfter(steps: List<MediaPauseStep>, okIndex: Int): Boolean =
        okIndex > 0 && steps.firstOrNull() == MediaPauseStep.TRANSPORT &&
            steps.getOrNull(okIndex) != MediaPauseStep.AUDIO_KEY
}

/** Переключение трека в конкретной сессии + сторож от «skip = пауза». Вызывать с main. */
object MediaSkip {
    private val main = Handler(Looper.getMainLooper())

    /** Растёт на каждое skip и на ручной play/pause: устаревший сторож молчит. */
    @Volatile
    private var token = 0

    /** Пользователь сам нажал play/pause — не возвращать play() после skip. */
    fun invalidate() {
        token++
    }

    /** Пакеты, чья сессия молча игнорирует наш transport (см. [MediaPausePlan]). Память процесса. */
    private val deaf = java.util.Collections.synchronizedSet(HashSet<String>())

    fun isDeaf(pkg: String?): Boolean = pkg != null && pkg in deaf

    fun markDeaf(pkg: String?) {
        if (!pkg.isNullOrBlank() && deaf.add(pkg)) note("media: $pkg не слушает transport — дальше медиа-кнопкой")
    }

    /**
     * @param ctx нужен для проверки перемотки и обхода через `MediaSessionService`
     *   ([MediaStarter.serviceKey]); null (виджет) — как раньше, без проверки.
     */
    fun skip(controller: MediaController, forward: Boolean, ctx: android.content.Context? = null): Boolean = runCatching {
        val ps = controller.playbackState
        val wasPlaying = ps?.state == PlaybackState.STATE_PLAYING
        val actions = ps?.actions ?: 0L
        val pkg = controller.packageName
        val seekFallback = MusicPackages.prefersSeekSkip(pkg)
        when (MediaSkipPlan.method(actions, forward, seekFallback)) {
            MediaSkipMethod.SEEK -> {
                // Трек не меняется — сторож «skip = пауза» не нужен.
                val my = ++token
                if (ctx != null && isDeaf(pkg) && seekByKey(ctx, controller, forward)) return@runCatching true
                val duration = controller.metadata
                    ?.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                val before = livePosition(ps)
                val at = android.os.SystemClock.elapsedRealtime()
                if (MediaSkipPlan.seekViaTransport(actions, forward)) {
                    if (forward) controller.transportControls.fastForward()
                    else controller.transportControls.rewind()
                } else {
                    controller.transportControls.seekTo(MediaSkipPlan.seekTarget(before, duration, forward))
                }
                // Позиция известна — проверяем, что перемотка случилась; нет — клавишей в сервис/сессию.
                if (ctx != null && (ps?.position ?: -1L) >= 0L) {
                    val speed = if (wasPlaying) (ps?.playbackSpeed ?: 1f) else 0f
                    main.postDelayed({
                        verifySeek(ctx, controller, forward, before, at, speed, duration, my)
                    }, MediaSkipPlan.SEEK_CHECK_MS)
                }
                return@runCatching true
            }
            MediaSkipMethod.TRANSPORT ->
                if (forward) controller.transportControls.skipToNext()
                else controller.transportControls.skipToPrevious()
            MediaSkipMethod.MEDIA_BUTTON -> {
                val key = MediaSkipPlan.keyCode(forward)
                controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
                controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            }
        }
        val my = ++token
        if (wasPlaying) {
            for (delay in MediaSkipPlan.RESUME_CHECKS_MS) {
                main.postDelayed({ resumeIfStopped(controller, my) }, delay)
            }
        }
        true
    }.getOrDefault(false)

    private fun verifySeek(
        ctx: android.content.Context, controller: MediaController, forward: Boolean,
        before: Long, at: Long, speed: Float, duration: Long, my: Int
    ) {
        if (my != token) return // уже следующее нажатие
        val ps = runCatching { controller.playbackState }.getOrNull() ?: return
        if (ps.position < 0L) return
        val expected = before + ((android.os.SystemClock.elapsedRealtime() - at).coerceAtLeast(0L) * speed).toLong()
        val actual = livePosition(ps)
        if (MediaSkipPlan.seekApplied(expected, actual, forward, duration)) return
        note("media: перемотка ${controller.packageName} не сдвинула позицию ($expected → $actual), клавишей")
        if (seekByKey(ctx, controller, forward)) {
            val base = livePosition(ps)
            val t = android.os.SystemClock.elapsedRealtime()
            main.postDelayed({
                val after = runCatching { controller.playbackState }.getOrNull() ?: return@postDelayed
                if (after.position < 0L) return@postDelayed
                val exp = base + ((android.os.SystemClock.elapsedRealtime() - t).coerceAtLeast(0L) * speed).toLong()
                if (MediaSkipPlan.seekApplied(exp, livePosition(after), forward, duration)) markDeaf(controller.packageName)
            }, MediaSkipPlan.SEEK_CHECK_MS)
        }
    }

    /** Перемотка клавишей FAST_FORWARD/REWIND: в `MediaSessionService` media3, иначе в саму сессию. */
    private fun seekByKey(ctx: android.content.Context, controller: MediaController, forward: Boolean): Boolean {
        val key = MediaSkipPlan.seekKey(forward)
        if (MediaStarter.serviceKey(ctx, controller.packageName, key)) return true
        return runCatching {
            controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
            controller.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, key))
            true
        }.getOrDefault(false)
    }

    private fun note(text: String) {
        runCatching { Journal.line(text) }
    }

    /** Позиция «сейчас»: PlaybackState хранит сэмпл + метку времени. */
    private fun livePosition(ps: PlaybackState?): Long {
        ps ?: return 0L
        val base = ps.position.coerceAtLeast(0L)
        if (ps.state != PlaybackState.STATE_PLAYING || ps.lastPositionUpdateTime <= 0L) return base
        val elapsed = android.os.SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime
        return base + (elapsed.coerceAtLeast(0L) * ps.playbackSpeed).toLong()
    }

    private fun resumeIfStopped(controller: MediaController, my: Int) {
        if (my != token) return
        val state = runCatching { controller.playbackState?.state }.getOrNull()
        if (state == PlaybackState.STATE_PLAYING) {
            token++ // трек переключился и играет — сторож больше не нужен
            return
        }
        if (!MediaSkipPlan.shouldResume(wasPlaying = true, stateAfter = state, inCall = CallResume.inCall)) return
        // Одна попытка: дальше пауза — уже решение пользователя/плеера.
        token++
        runCatching { controller.transportControls.play() }
    }
}
