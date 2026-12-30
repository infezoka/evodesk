package com.evolute.evodeck.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import java.io.File

/** Способ поднять воспроизведение. Порядок в плане — от самого точного к самому общему. */
enum class MediaStartStep {
    /** Активная медиасессия пакета: transportControls.play(). */
    SESSION_PLAY,
    /** Клавиша PLAY в сессию этого пакета (не системная): для плееров, глухих к transportControls. */
    SESSION_BUTTON,
    /**
     * `ACTION_MEDIA_BUTTON` (PLAY) интентом в `MediaSessionService` media3 этого пакета
     * (`startService`). media3 выполняет его от имени своего доверенного контроллера уведомления —
     * обход на случай, если команды нашего `MediaController` сессия молча отбрасывает (StreamTube).
     */
    SERVICE_BUTTON,
    /** Подключиться к MediaBrowserService плеера (поднимает сервис и сессию) и вызвать play(). */
    BROWSER_PLAY,
    /** Явный ACTION_MEDIA_BUTTON (KEYCODE_MEDIA_PLAY) в MediaButtonReceiver плеера. */
    MEDIA_BUTTON,
    /** Системный медиа-ключ PLAY: уходит последней медиасессии. */
    AUDIO_KEY
}

/** Чистая часть: какие шаги пробовать. Тестируется на JVM. */
object MediaStartPlan {
    /**
     * [globalKey] — можно ли закончить системной клавишей. Она уходит в последнюю медиасессию системы, а не
     * в запрошенный пакет: для Кинопоиска/StreamTube могла бы заиграть Яндекс Музыка, поэтому им вместо неё —
     * клавиша в их собственную сессию.
     */
    fun steps(
        hasSession: Boolean,
        hasBrowserService: Boolean,
        hasButtonReceiver: Boolean,
        globalKey: Boolean = true,
        hasSessionService: Boolean = false
    ): List<MediaStartStep> =
        buildList {
            if (hasSession) add(MediaStartStep.SESSION_PLAY)
            if (hasSession && !globalKey) add(MediaStartStep.SESSION_BUTTON)
            // Только при живой сессии: холодный старт через сервис без экрана media3 не обещает.
            if (hasSession && !globalKey && hasSessionService) add(MediaStartStep.SERVICE_BUTTON)
            if (hasBrowserService) add(MediaStartStep.BROWSER_PLAY)
            if (hasButtonReceiver) add(MediaStartStep.MEDIA_BUTTON)
            if (globalKey) add(MediaStartStep.AUDIO_KEY)
        }

    /** Системная клавиша — только ЯМ (как раньше) и BT-музыке телефона. */
    fun globalKeyAllowed(pkg: String): Boolean = MusicPackages.isYandex(pkg) || pkg == "com.android.bluetooth"

    /** Плеер принял команду и грузится: следующий шаг не нужен, только подождать. */
    fun isLoading(state: Int?): Boolean =
        state == android.media.session.PlaybackState.STATE_BUFFERING ||
            state == android.media.session.PlaybackState.STATE_CONNECTING

    /** Ключ всегда PLAY (не PLAY_PAUSE): повтор шага не поставит трек на паузу. */
    const val KEY_CODE = KeyEvent.KEYCODE_MEDIA_PLAY

    /**
     * Запуск подтверждён? Для ЯМ/BT (системная клавиша разрешена) — как раньше, любой играющий плеер
     * ([anyPlaying]). Для Кинопоиска/StreamTube — только сам целевой пакет ([targetState]): залипшая в
     * PLAYING чужая сессия (BT, ЯМ после потери фокуса) иначе обрывала цепочку на первом шаге.
     */
    fun confirmed(globalKey: Boolean, anyPlaying: Boolean, targetState: Int?): Boolean =
        if (globalKey) anyPlaying
        else targetState == android.media.session.PlaybackState.STATE_PLAYING
}

/**
 * Выбор пакета Яндекс Музыки: на машине может стоять полная `ru.yandex.music`
 * и/или Yandex Music Lite (`YandexMusicLite.KorenskoyR`). Чистые функции, JVM-тесты.
 */
object MusicPackages {
    const val YANDEX_MUSIC = "ru.yandex.music"
    const val YANDEX_MUSIC_LITE = "YandexMusicLite.KorenskoyR"

    /** Я.Музыка Car: отдельная сборка, в [YANDEX_FAMILY] не входит — вместо других её не поднимаем. */
    const val YANDEX_MUSIC_CAR = "app.yamusic.car"

    /** Порядок предпочтения: Lite (выбор пользователя), затем полная версия. */
    val YANDEX_FAMILY: List<String> = listOf(YANDEX_MUSIC_LITE, YANDEX_MUSIC)

    fun isYandex(pkg: String?): Boolean = pkg != null && pkg in YANDEX_FAMILY

    /**
     * StreamTube (github.com/bolatbekb/StreamTube-releases, 0.3.6): media3 1.11
     * `MediaSessionService` `io.github.streamtube.android.player.PlaybackService`,
     * без MediaBrowserService и без MediaButtonReceiver в манифесте (медиа-кнопка сессии —
     * PendingIntent на этот сервис, его же зовёт [MediaStarter.serviceKey]). Плеер сессии —
     * ForwardingPlayer «queuePlayer» над ExoPlayer: сам добавляет SEEK_TO_NEXT/PREVIOUS (своя
     * очередь похожих), колбэк `onMediaButtonEvent` ловит только коды 293/353. Сессия видна в
     * `getActiveSessions`, пока процесс/сервис жив (выгружается «app idle» через ~10 мин паузы).
     */
    const val STREAMTUBE = "io.github.streamtube.android"

    /**
     * Видеоплееры, где «следующий» без очереди = перемотка (см. [MediaSkipMethod.SEEK]).
     * Список явный: ЯМ/Кинопоиск/BT не трогаем.
     */
    val SEEK_SKIP_PACKAGES: Set<String> = setOf(STREAMTUBE)

    fun prefersSeekSkip(pkg: String?): Boolean = pkg != null && pkg in SEEK_SKIP_PACKAGES

    /** Lite, если установлена, иначе `ru.yandex.music` (даже если не найдена — старое поведение). */
    fun preferred(installed: (String) -> Boolean): String =
        YANDEX_FAMILY.firstOrNull { runCatching { installed(it) }.getOrDefault(false) } ?: YANDEX_MUSIC

    /**
     * Какой пакет реально запускать для запроса [requested]:
     * * пусто → [preferred];
     * * у запрошенного пакета есть активная сессия → он (не переключаем играющий плеер);
     * * любой пакет Яндекс Музыки → [preferred] (старые настройки с `ru.yandex.music`
     *   поднимают Lite, если она стоит; Lite без установки → полная версия);
     * * другой явный пакет → как есть.
     */
    fun resolve(
        requested: String?,
        hasSession: (String) -> Boolean,
        installed: (String) -> Boolean
    ): String {
        val req = requested?.trim()?.takeIf { it.isNotEmpty() } ?: return preferred(installed)
        if (runCatching { hasSession(req) }.getOrDefault(false)) return req
        if (!isYandex(req)) return req
        // Сессия есть у другого пакета Яндекса — продолжаем его, а не поднимаем второй плеер.
        YANDEX_FAMILY.firstOrNull { runCatching { hasSession(it) }.getOrDefault(false) }?.let { return it }
        return preferred(installed)
    }
}

/**
 * Запуск воспроизведения без открытия UI плеера.
 *
 * Проблема (1.34): Яндекс Музыка после холодного старта не имеет активной
 * сессии, а `transportControls.play()` старой сессии игнорирует — играть
 * начинала только после ручного открытия приложения. Здесь шаги идут по
 * очереди; после каждого ждём [CHECK_MS] и проверяем по [MediaMonitor], играет
 * ли уже что-то. Все ключи — PLAY, поэтому лишний шаг не ставит паузу.
 * Журнал — `files/media-start.log` (logcat на этой прошивке не виден).
 */
object MediaStarter {
    /**
     * Базовый пакет «Яндекс Музыка» (совместимость старых настроек и тестов).
     * Реальный пакет выбирает [musicPackage]/[resolvePackage]: Lite, если установлена.
     */
    const val DEFAULT_PACKAGE = MusicPackages.YANDEX_MUSIC
    const val LITE_PACKAGE = MusicPackages.YANDEX_MUSIC_LITE
    private const val CHECK_MS = 1_500L
    /** Сколько раз по [CHECK_MS] ждать загрузку видео/трека. */
    private const val LOADING_CHECKS = 6
    private const val BROWSER_HOLD_MS = 20_000L
    private const val LOG_MAX = 64 * 1024L

    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var browser: MediaBrowser? = null

    /** Установлен ли пакет (видимость — `<queries>` в манифесте). */
    fun isInstalled(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.getApplicationInfo(pkg, 0).enabled
    }.getOrDefault(false)

    /** Предпочитаемая Яндекс Музыка на этой машине: Lite, иначе `ru.yandex.music`. */
    fun musicPackage(ctx: Context): String {
        val app = ctx.applicationContext
        return MusicPackages.preferred { isInstalled(app, it) }
    }

    /** Пакет для запуска по запросу [pkg] (см. [MusicPackages.resolve]). */
    fun resolvePackage(ctx: Context, pkg: String?): String {
        val app = ctx.applicationContext
        return MusicPackages.resolve(
            requested = pkg,
            hasSession = { MediaMonitor.hasSessionFor(it) },
            installed = { isInstalled(app, it) }
        )
    }

    /** Можно ли поднять пакет без его экрана и без сессии. */
    fun canStart(ctx: Context, pkg: String): Boolean {
        val app = ctx.applicationContext
        return browserService(app, pkg) != null || buttonReceiver(app, pkg) != null
    }

    /**
     * Поднять ровно [pkg] (сервис/receiver самого пакета), без замены на Яндекс Музыку и без системной
     * клавиши. false — у пакета нечем подняться без экрана.
     */
    fun playOnly(ctx: Context, pkg: String): Boolean {
        val app = ctx.applicationContext
        val plan = MediaStartPlan.steps(
            hasSession = false,
            hasBrowserService = browserService(app, pkg) != null,
            hasButtonReceiver = buttonReceiver(app, pkg) != null,
            globalKey = false
        )
        log(app, "playOnly $pkg plan=$plan")
        if (plan.isEmpty()) return false
        main.post { runStep(app, pkg, plan, 0, ++generation) }
        return true
    }

    fun play(ctx: Context, pkg: String? = null) {
        val app = ctx.applicationContext
        main.post {
            val target = resolvePackage(app, pkg)
            if (target != pkg) log(app, "resolve ${pkg ?: "-"} -> $target")
            val gen = ++generation
            val plan = MediaStartPlan.steps(
                hasSession = MediaMonitor.hasSessionFor(target),
                hasBrowserService = browserService(app, target) != null,
                hasButtonReceiver = buttonReceiver(app, target) != null,
                globalKey = MediaStartPlan.globalKeyAllowed(target),
                hasSessionService = sessionService(app, target) != null
            )
            log(app, "play $target plan=$plan ${MediaMonitor.pkgSession(app, target).describe}")
            runStep(app, target, plan, 0, gen)
        }
    }

    /** Оборвать текущую цепочку шагов (например, трек уже переключён skip-ом). */
    fun cancel() {
        main.post { generation++ }
    }

    private fun runStep(ctx: Context, pkg: String, plan: List<MediaStartStep>, index: Int, gen: Int) {
        if (gen != generation) return
        val step = plan.getOrNull(index) ?: run {
            log(ctx, "done: not confirmed playing")
            return
        }
        val ok = runCatching { execute(ctx, pkg, step) }
            .onFailure { log(ctx, "$step failed: ${it.javaClass.simpleName}: ${it.message}") }
            .getOrDefault(false)
        log(ctx, "$step sent=$ok")
        main.postDelayed({ confirm(ctx, pkg, plan, index, gen, 1) }, if (ok) CHECK_MS else 0L)
    }

    private fun confirm(ctx: Context, pkg: String, plan: List<MediaStartStep>, index: Int, gen: Int, n: Int) {
        if (gen != generation) return
        val step = plan[index]
        val s = MediaMonitor.pkgSession(ctx, pkg)
        val global = MediaStartPlan.globalKeyAllowed(pkg)
        val any = global && (MediaMonitor.playingPackage(ctx) != null || MediaMonitor.state.value.playing)
        if (MediaStartPlan.confirmed(global, any, s.state)) {
            log(ctx, "playing after $step")
            if (!global) MediaMonitor.noteStarted(pkg)
            return
        }
        if (MediaStartPlan.isLoading(s.state) && n < LOADING_CHECKS) {
            main.postDelayed({ confirm(ctx, pkg, plan, index, gen, n + 1) }, CHECK_MS)
            return
        }
        log(ctx, "$step: не играет, ${s.describe}")
        runStep(ctx, pkg, plan, index + 1, gen)
    }

    private fun execute(ctx: Context, pkg: String, step: MediaStartStep): Boolean {
        return when (step) {
        MediaStartStep.SESSION_PLAY -> MediaMonitor.sessionPlay(pkg)
        MediaStartStep.SESSION_BUTTON -> MediaMonitor.buttonPlay(ctx, pkg)
        MediaStartStep.SERVICE_BUTTON -> serviceKey(ctx, pkg, MediaStartPlan.KEY_CODE)
        MediaStartStep.BROWSER_PLAY -> browserPlay(ctx, pkg)
        MediaStartStep.MEDIA_BUTTON -> {
            val comp = buttonReceiver(ctx, pkg) ?: return false
            for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                ctx.sendBroadcast(
                    Intent(Intent.ACTION_MEDIA_BUTTON)
                        .setComponent(comp)
                        .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, MediaStartPlan.KEY_CODE))
                )
            }
            true
        }
        MediaStartStep.AUDIO_KEY -> {
            val am = ctx.getSystemService(AudioManager::class.java) ?: return false
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, MediaStartPlan.KEY_CODE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, MediaStartPlan.KEY_CODE))
            true
        }
        }
    }

    private fun browserPlay(ctx: Context, pkg: String): Boolean {
        val comp = browserService(ctx, pkg) ?: return false
        disconnectBrowser()
        lateinit var b: MediaBrowser
        b = MediaBrowser(ctx, comp, object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val mb = b
                runCatching {
                    val c = MediaController(ctx, mb.sessionToken)
                    c.transportControls.play()
                    log(ctx, "browser connected, play() sent")
                }.onFailure { log(ctx, "browser play failed: ${it.message}") }
                // Держим подключение, пока плеер уводит сервис в foreground.
                main.postDelayed({ if (browser === mb) disconnectBrowser() }, BROWSER_HOLD_MS)
            }

            override fun onConnectionFailed() {
                log(ctx, "browser connection refused")
                if (browser === b) browser = null
            }

            override fun onConnectionSuspended() {
                if (browser === b) browser = null
            }
        }, null)
        browser = b
        b.connect()
        return true
    }

    private fun disconnectBrowser() {
        browser?.let { runCatching { it.disconnect() } }
        browser = null
    }

    private fun browserService(ctx: Context, pkg: String): ComponentName? = runCatching {
        ctx.packageManager.queryIntentServices(
            Intent("android.media.browse.MediaBrowserService").setPackage(pkg), 0
        ).firstOrNull()?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
    }.getOrNull()

    /** `MediaSessionService` media3 пакета (StreamTube: `.player.PlaybackService`); null — нет/не виден. */
    fun sessionService(ctx: Context, pkg: String?): ComponentName? = runCatching {
        if (pkg.isNullOrBlank()) return null
        ctx.packageManager.queryIntentServices(Intent(MEDIA3_SERVICE).setPackage(pkg), 0)
            .firstOrNull { it.serviceInfo?.exported == true }
            ?.serviceInfo?.let { ComponentName(it.packageName, it.name) }
    }.getOrNull()

    /**
     * Медиа-клавиша [keyCode] интентом `ACTION_MEDIA_BUTTON` в `MediaSessionService` media3 пакета
     * [pkg] (только ACTION_DOWN — media3 действует по нему). `startService`, не
     * `startForegroundService`: на паузе media3 не обязан уходить в foreground, ANR плееру не нужен.
     * Плеер выгружен (фоновый запуск запрещён) — false, ничего не происходит.
     */
    fun serviceKey(ctx: Context, pkg: String?, keyCode: Int): Boolean = runCatching {
        val comp = sessionService(ctx, pkg) ?: return false
        ctx.startService(
            Intent(Intent.ACTION_MEDIA_BUTTON)
                .setComponent(comp)
                .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        ) != null
    }.onFailure { log(ctx, "serviceKey $pkg $keyCode: ${it.javaClass.simpleName}: ${it.message}") }
        .getOrDefault(false)

    private const val MEDIA3_SERVICE = "androidx.media3.session.MediaSessionService"

    private fun buttonReceiver(ctx: Context, pkg: String): ComponentName? = runCatching {
        ctx.packageManager.queryBroadcastReceivers(
            Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg), 0
        ).firstOrNull()?.activityInfo?.let { ComponentName(it.packageName, it.name) }
    }.getOrNull()

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "media-start.log")
            if (f.length() > LOG_MAX) f.delete()
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}
