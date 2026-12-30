package com.evolute.evodeck.core.wheel

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import com.evolute.evodeck.core.CallResume
import com.evolute.evodeck.core.CallResumeLogic
import com.evolute.evodeck.core.MediaListenerService
import com.evolute.evodeck.core.MediaMonitor
import com.evolute.evodeck.core.MediaPausePlan
import com.evolute.evodeck.core.MediaPauseStep
import com.evolute.evodeck.core.MediaSkip
import com.evolute.evodeck.core.MediaSkipMethod
import com.evolute.evodeck.core.MediaSkipPlan
import com.evolute.evodeck.core.MediaStarter
import com.evolute.evodeck.core.MusicPackages

/**
 * Чистый выбор сессии для кнопок руля (JVM-тесты). Порядок `getActiveSessions` —
 * приоритет системы (последняя активная первой), его сохраняем.
 */
object ActiveMediaPolicy {
    /**
     * @param startedAt когда пакет последний раз начал играть ([MediaMonitor.playingSince],
     *   `elapsedRealtime`), 0 — неизвестно.
     */
    data class Session(val pkg: String?, val state: Int?, val startedAt: Long = 0L)

    fun isPlaying(state: Int?): Boolean =
        state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

    /** Индекс первой играющей/буферизующей сессии, -1 — нет. */
    fun playingIndex(sessions: List<Session>): Int = sessions.indexOfFirst { isPlaying(it.state) }

    /**
     * Главный играющий поток: из играющих — тот, что **заиграл позже всех** (фронт PLAYING в
     * [MediaMonitor]); при равенстве/неизвестности — порядок системы. Без этого сессия, залипшая в
     * PLAYING (BT-приёмник или ЯМ после потери фокуса, выше в списке системы), забирала паузу и
     * перемотку себе, а реально звучащий StreamTube не реагировал. Сессия телефона — не плеер.
     */
    fun primaryIndex(sessions: List<Session>): Int {
        var best = -1
        sessions.forEachIndexed { i, s ->
            if (!isPlaying(s.state) || s.pkg == TELECOM) return@forEachIndexed
            if (best < 0 || s.startedAt > sessions[best].startedAt) best = i
        }
        return best
    }

    /** Прочие играющие сессии (кроме [primary] и телефона): на «паузу» встают все — нужна тишина. */
    fun otherPlaying(sessions: List<Session>, primary: Int): List<Int> =
        sessions.indices.filter { it != primary && isPlaying(sessions[it].state) && sessions[it].pkg != TELECOM }

    private const val TELECOM = "com.android.server.telecom"

    /**
     * Индекс сессии пакета, игравшего последним, -1 — нет. Сессии с ошибкой/без
     * состояния не берём: play() в такую — запуск «мёртвого» плеера вместо ЯМ.
     */
    fun lastIndex(sessions: List<Session>, lastPlaying: String?): Int {
        if (lastPlaying.isNullOrBlank()) return -1
        return sessions.indexOfFirst {
            it.pkg == lastPlaying && when (it.state) {
                null, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR -> false
                else -> true
            }
        }
    }

    /** Сессии не плееров: BT-приёмник (телефон) и кнопка гарнитуры. */
    private val NOT_PLAYERS = setOf("com.android.bluetooth", "com.android.server.telecom")

    /**
     * Что продолжать, когда ничего не играет: игравший последним, а если это неизвестно (процесс
     * EvoDeck перезапущен) — первая сессия на паузе в порядке системы. Без этого после обновления
     * или выгрузки EvoDeck «играть» поднимало Яндекс Музыку вместо стоящего на паузе видео.
     */
    fun resumeIndex(sessions: List<Session>, lastPlaying: String?): Int =
        if (!lastPlaying.isNullOrBlank()) lastIndex(sessions, lastPlaying)
        else sessions.indexOfFirst { it.state == PlaybackState.STATE_PAUSED && it.pkg !in NOT_PLAYERS }
}

/**
 * Медиа-действия кнопок руля с прицелом на Яндекс Музыку.
 *
 * Почему не `AudioManager.dispatchMediaKeyEvent`: после холодного старта у ЯМ
 * нет активной сессии, и системный ключ уходит в никуда (или в чужой плеер).
 * Поэтому порядок такой:
 *
 * 0. активный поток важнее ЯМ: играющая сессия любого плеера (Кинопоиск, StreamTube,
 *    BT; из нескольких «играющих» — заигравшая последней, [ActiveMediaPolicy.primaryIndex])
 *    → пауза с проверкой ([MediaPausePlan]) / переключение в ней; ничего не играет, но
 *    сессия плеера, игравшего последним, жива → play()/переключение в ней. У StreamTube
 *    «вперёд/назад» = перемотка ±15 с ([MediaSkipMethod.SEEK]);
 * 1. прямая сессия ЯМ (`MediaSessionManager.getActiveSessions` через
 *    `MediaListenerService`) → `TransportControls.play/pause/skipTo…`;
 * 2. сессии нет → [MediaStarter.play] (4 шага: сессия → MediaBrowser →
 *    медиа-кнопка → системный ключ), он же поднимает плеер без UI;
 * 3. для next/prev после подъёма ждём появления сессии и повторяем;
 * 4. последний откат — системный медиа-ключ.
 *
 * Все методы можно звать с любого потока: таймеры и вызовы сессии — на main.
 */
object WheelMedia {
    val MUSIC_PACKAGE: String = MediaStarter.DEFAULT_PACKAGE

    private const val RETRY_MS = 1_000L
    private const val RETRIES = 4

    private val main = Handler(Looper.getMainLooper())

    /** Играть/пауза. Возвращает описание для журнала (и пишет его в журнал руля). */
    fun toggle(ctx: Context): String = toggleImpl(ctx).also { WheelLog.add("медиа: → $it") }

    private fun toggleImpl(ctx: Context): String {
        val app = ctx.applicationContext
        MediaSkip.invalidate()
        MediaStarter.cancel()
        CallResume.onUserToggle()
        pauseGen++ // прошлая цепочка проверок паузы больше не нужна
        val sessions = allSessions(app)
        val infos = sessions.map(::info)
        WheelLog.add("медиа: play/pause, сессии: ${describe(sessions, infos)}")
        // Активный поток важнее Яндекс Музыки: если играет Кинопоиск/StreamTube/другой
        // плеер, кнопка должна ставить его на паузу, а не запускать ЯМ.
        val primary = ActiveMediaPolicy.primaryIndex(infos)
        val active = sessions.getOrNull(primary)
        if (active != null) {
            val pkg = active.packageName ?: "?"
            MediaMonitor.notePlaying(active.packageName)
            // Остальные «играющие» (часто залипшие) — тоже на паузу, без проверки.
            for (i in ActiveMediaPolicy.otherPlaying(infos, primary)) {
                runCatching { sessions[i].transportControls.pause() }
            }
            pauseVerified(app, active)
            return "пауза ($pkg)"
        }
        // Ничего не играет, но поток, игравший последним (StreamTube/Кинопоиск на паузе),
        // ещё держит сессию — продолжаем его, а не поднимаем ЯМ.
        val last = lastSession(sessions)
        if (last != null && !MusicPackages.isYandex(last.packageName)) {
            // Не голый play(): MediaStarter ждёт загрузку видео и повторяет клавишей в ту же сессию,
            // Яндекс Музыку для чужого пакета не поднимает.
            MediaStarter.play(app, last.packageName)
            return "играет (${last.packageName})"
        }
        // Плеер закрыт (сессии нет), но умеет подняться без экрана — его, а не ЯМ.
        val gone = MediaMonitor.resumePackage()
        if (last == null && gone != null && !MusicPackages.isYandex(gone) && CallResumeLogic.resumable(gone) &&
            sessions.none { it.packageName == gone } && !musicActive(app) && MediaStarter.canStart(app, gone)
        ) {
            MediaStarter.play(app, gone)
            return "запуск $gone через MediaStarter"
        }
        val c = sessionFor(sessions, MUSIC_PACKAGE)
        if (c != null) {
            val playing = c.playbackState?.state == PlaybackState.STATE_PLAYING
            val ok = runCatching {
                if (playing) c.transportControls.pause() else c.transportControls.play()
                true
            }.getOrDefault(false)
            if (ok) return if (playing) "пауза (сессия ЯМ)" else "играет (сессия ЯМ)"
        }
        // Сессии нет. Если что-то уже играет (другой плеер/радио) — ставим паузу
        // системным ключом, иначе поднимаем Яндекс Музыку через MediaStarter.
        if (musicActive(app)) {
            main.post { dispatch(app, KeyEvent.KEYCODE_MEDIA_PAUSE) }
            return "пауза (системный ключ)"
        }
        MediaStarter.play(app, MUSIC_PACKAGE)
        return "запуск ЯМ через MediaStarter"
    }

    /** Только пауза, без переключения: голосовая команда не должна включить музыку. Встают все играющие. */
    fun pause(ctx: Context): String {
        val app = ctx.applicationContext
        MediaSkip.invalidate()
        MediaStarter.cancel()
        CallResume.onUserToggle()
        val sessions = allSessions(app)
        val infos = sessions.map(::info)
        val primary = ActiveMediaPolicy.primaryIndex(infos)
        for (i in ActiveMediaPolicy.otherPlaying(infos, primary)) runCatching { sessions[i].transportControls.pause() }
        val c = sessions.getOrNull(primary) ?: lastSession(sessions)
        if (c == null) {
            pauseGen++
            if (musicActive(app)) main.post { dispatch(app, KeyEvent.KEYCODE_MEDIA_PAUSE) }
            return "пауза (системный ключ)".also { WheelLog.add("медиа: → $it") }
        }
        // Плеер, приглушённый на время записи голоса, стоит в PAUSED, но собирается продолжить: pause() это отменяет.
        pauseVerified(app, c)
        return "пауза (${c.packageName})".also { WheelLog.add("медиа: → $it") }
    }

    /** Только играть. Если уже играет — ничего. */
    fun resume(ctx: Context): String {
        val sessions = allSessions(ctx.applicationContext)
        sessions.getOrNull(ActiveMediaPolicy.primaryIndex(sessions.map(::info)))?.let { return "уже играет (${it.packageName})" }
        return toggle(ctx)
    }

    fun next(ctx: Context): String = skip(ctx, forward = true).also { WheelLog.add("медиа: → $it") }

    fun previous(ctx: Context): String = skip(ctx, forward = false).also { WheelLog.add("медиа: → $it") }

    private fun skip(ctx: Context, forward: Boolean): String {
        val app = ctx.applicationContext
        val label = if (forward) "следующий" else "предыдущий"
        val sessions = allSessions(app)
        val infos = sessions.map(::info)
        // Сначала активный играющий поток (Кинопоиск, StreamTube и др.), затем поток,
        // игравший последним (на паузе), потом ЯМ.
        val active = sessions.getOrNull(ActiveMediaPolicy.primaryIndex(infos))
            ?.also { MediaMonitor.notePlaying(it.packageName) }
            ?: lastSession(sessions)
        WheelLog.add(
            "медиа: $label, сессии: ${describe(sessions, infos)} → ${active?.packageName ?: "нет активной"}"
        )
        if (active != null && sendSkip(app, active, forward)) {
            val how = if (MusicPackages.prefersSeekSkip(active.packageName) &&
                MediaSkipPlan.method(active.playbackState?.actions ?: 0L, forward, true) == MediaSkipMethod.SEEK
            ) ", перемотка" else ""
            return "$label (${active.packageName ?: "активный плеер"}$how)"
        }
        val direct = sessionFor(sessions, MUSIC_PACKAGE)
        if (direct != null && sendSkip(app, direct, forward)) return "$label (сессия ЯМ)"
        // Музыка уже играет, а сессии ЯМ не видно: НЕ гоняем PLAY-цепочку MediaStarter
        // (её PLAY-кнопки в receiver плеера после skip ставили паузу) — только NEXT/PREV.
        if (musicActive(app)) {
            fallbackSkip(app, forward)
            return "$label (музыка играет, без подъёма ЯМ)"
        }
        // Холодный старт: поднимаем ЯМ и ждём сессию, потом переключаем.
        MediaStarter.play(app, MUSIC_PACKAGE)
        retrySkip(app, forward, attempt = 0)
        return "$label: поднимаю ЯМ и переключаю"
    }

    private fun retrySkip(ctx: Context, forward: Boolean, attempt: Int) {
        main.postDelayed({
            val c = sessionFor(allSessions(ctx), MUSIC_PACKAGE)
            if (c != null && sendSkip(ctx, c, forward)) {
                // Остаток PLAY-цепочки после переключения не нужен: он и ставил паузу.
                MediaStarter.cancel()
                WheelLog.add(if (forward) "медиа: следующий трек ✓" else "медиа: предыдущий трек ✓")
                return@postDelayed
            }
            if (attempt + 1 >= RETRIES) {
                fallbackSkip(ctx, forward)
                return@postDelayed
            }
            retrySkip(ctx, forward, attempt + 1)
        }, RETRY_MS)
    }

    /** Сессии так и не появилось: последний откат — системный ключ. */
    private fun fallbackSkip(ctx: Context, forward: Boolean) {
        // Либо сессия монитора, либо системный ключ — не оба (иначе двойной skip).
        val viaMonitor = runCatching {
            if (forward) MediaMonitor.next() else MediaMonitor.previous()
        }.getOrDefault(false)
        if (!viaMonitor) main.post {
            dispatch(
                ctx,
                if (forward) KeyEvent.KEYCODE_MEDIA_NEXT else KeyEvent.KEYCODE_MEDIA_PREVIOUS
            )
        }
        WheelLog.add(
            if (forward) "медиа: следующий (системный ключ, сессии ЯМ нет)"
            else "медиа: предыдущий (системный ключ, сессии ЯМ нет)"
        )
    }

    private fun sendSkip(ctx: Context, controller: MediaController, forward: Boolean): Boolean =
        MediaSkip.skip(controller, forward, ctx)

    /** Растёт на каждое нажатие play/pause: старая цепочка проверок паузы молчит. */
    @Volatile
    private var pauseGen = 0

    /**
     * Пауза с проверкой ([MediaPausePlan]): шаг → через [MediaPausePlan.CHECK_MS] состояние сессии →
     * если всё ещё играет, следующий канал (сервис media3 → кнопка в сессию → системная PAUSE).
     */
    private fun pauseVerified(ctx: Context, c: MediaController) {
        val pkg = c.packageName
        val steps = MediaPausePlan.steps(
            hasService = MediaStarter.sessionService(ctx, pkg) != null,
            transportDeaf = MediaSkip.isDeaf(pkg)
        )
        val gen = ++pauseGen
        main.post { pauseStep(ctx, c, steps, 0, gen) }
    }

    private fun pauseStep(ctx: Context, c: MediaController, steps: List<MediaPauseStep>, index: Int, gen: Int) {
        if (gen != pauseGen) return
        val step = steps.getOrNull(index) ?: run {
            WheelLog.add("медиа: ${c.packageName} так и не встал на паузу (${steps.joinToString()})")
            return
        }
        val sent = runCatching {
            when (step) {
                MediaPauseStep.TRANSPORT -> { c.transportControls.pause(); true }
                MediaPauseStep.SERVICE_BUTTON ->
                    MediaStarter.serviceKey(ctx, c.packageName, KeyEvent.KEYCODE_MEDIA_PAUSE)
                MediaPauseStep.SESSION_BUTTON -> {
                    c.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    c.dispatchMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
                    true
                }
                MediaPauseStep.AUDIO_KEY -> { dispatch(ctx, KeyEvent.KEYCODE_MEDIA_PAUSE); true }
            }
        }.getOrDefault(false)
        if (!sent) {
            pauseStep(ctx, c, steps, index + 1, gen)
            return
        }
        main.postDelayed({
            if (gen != pauseGen) return@postDelayed
            val state = runCatching { c.playbackState?.state }.getOrNull()
            if (!MediaPausePlan.stillPlaying(state)) {
                if (index > 0) WheelLog.add("медиа: ${c.packageName} на паузе после $step")
                if (MediaPausePlan.markDeafAfter(steps, index)) MediaSkip.markDeaf(c.packageName)
                return@postDelayed
            }
            WheelLog.add("медиа: ${c.packageName} после $step всё ещё state=$state")
            pauseStep(ctx, c, steps, index + 1, gen)
        }, MediaPausePlan.CHECK_MS)
    }

    /** Сессии для журнала: `пакет:state/actions(hex)/фронт`, по порядку системы. */
    private fun describe(sessions: List<MediaController>, infos: List<ActiveMediaPolicy.Session>): String =
        if (sessions.isEmpty()) "нет (доступ к уведомлениям?)"
        else sessions.indices.joinToString { i ->
            val actions = runCatching { sessions[i].playbackState?.actions }.getOrNull() ?: 0L
            val s = infos[i]
            "${s.pkg?.substringAfterLast('.')}:${s.state ?: "-"}/0x${java.lang.Long.toHexString(actions)}" +
                if (s.startedAt > 0L) "/t${s.startedAt / 1000}" else ""
        }

    private fun allSessions(ctx: Context): List<MediaController> = runCatching {
        val mgr = ctx.getSystemService(MediaSessionManager::class.java) ?: return emptyList()
        val listener = ComponentName(ctx, MediaListenerService::class.java)
        mgr.getActiveSessions(listener)
    }.getOrDefault(emptyList())

    private fun info(c: MediaController): ActiveMediaPolicy.Session = runCatching {
        ActiveMediaPolicy.Session(c.packageName, c.playbackState?.state, MediaMonitor.playingSince(c.packageName))
    }.getOrDefault(ActiveMediaPolicy.Session(null, null))

    /** Сессия пакета, игравшего последним ([ActiveMediaPolicy.resumeIndex]). */
    private fun lastSession(sessions: List<MediaController>): MediaController? =
        sessions.getOrNull(
            ActiveMediaPolicy.resumeIndex(sessions.map(::info), MediaMonitor.resumePackage())
        )

    /**
     * Активная сессия пакета. `getActiveSessions` требует включённого доступа к
     * уведомлениям (`MediaListenerService`); без него возвращаем null и работаем
     * через MediaStarter/системные ключи.
     */
    private fun sessionFor(sessions: List<MediaController>, pkg: String): MediaController? = runCatching {
        // Яндекс Музыка и Lite — одна «ЯМ»: подходит сессия любого из пакетов, играющая первой.
        if (MusicPackages.isYandex(pkg)) {
            val ym = sessions.filter { MusicPackages.isYandex(it.packageName) }
            ym.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: ym.firstOrNull()
        } else {
            sessions.firstOrNull { it.packageName == pkg }
        }
    }.getOrNull()

    private fun musicActive(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(AudioManager::class.java)?.isMusicActive == true
    }.getOrDefault(false)

    private fun dispatch(ctx: Context, keyCode: Int) {
        runCatching {
            val am = ctx.getSystemService(AudioManager::class.java) ?: return
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }.onFailure { WheelLog.add("медиа: ключ $keyCode не ушёл (${it.message})") }
    }
}
