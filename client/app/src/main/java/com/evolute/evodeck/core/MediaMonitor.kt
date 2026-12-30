package com.evolute.evodeck.core

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Метаданные активной медиасессии: трек, исполнитель, обложка, play/pause.
 * Требует разрешения «Доступ к уведомлениям» для MediaListenerService.
 *
 * Позиция воспроизведения хранится «сэмплом»: [State.positionAtElapsed] — позиция
 * на момент [State.positionAtWall] (монотонное `SystemClock.elapsedRealtime()`).
 * Живую позицию считает [State.positionNow], чтобы карточка могла тикать раз в
 * секунду без опроса сессии.
 */
object MediaMonitor {

    data class State(
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val art: Bitmap? = null,
        val playing: Boolean = false,
        val packageName: String? = null,
        val hasAccess: Boolean = false,
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        /** Позиция на момент [positionAtWall] (значение из PlaybackState). */
        val positionAtElapsed: Long = 0L,
        /** Монотонная метка времени сэмпла позиции; 0 — сэмпла ещё не было. */
        val positionAtWall: Long = 0L,
        val canSkipNext: Boolean = false,
        val canSkipPrevious: Boolean = false
    ) {
        val hasTrack: Boolean get() = !title.isNullOrBlank()

        /**
         * Позиция «прямо сейчас»: пока играет — экстраполяция от сэмпла, иначе
         * последняя известная позиция. Верхняя граница — длительность трека.
         */
        fun positionNow(): Long {
            if (!playing || positionAtWall <= 0L) return positionMs
            val elapsed = SystemClock.elapsedRealtime() - positionAtWall
            return advancePosition(positionAtElapsed, elapsed, playing, durationMs)
        }
    }

    /** Подпись источника, если пакет неизвестен или скрыт от запросов. */
    const val SOURCE_FALLBACK = "Медиа"

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * Пакет, который последним был замечен играющим (любой плеер: ЯМ, Кинопоиск,
     * StreamTube, BT). Нужен рулю: после паузы «играть» продолжает этот поток, а не
     * поднимает Яндекс Музыку. Только память процесса.
     */
    @Volatile
    var lastPlayingPackage: String? = null
        private set

    /**
     * Когда [lastPlayingPackage] последний раз видели играющим (`elapsedRealtime`;
     * на переходе «играл → пауза» — момент паузы). 0 — не видели. Нужен [CallResume]:
     * плеер ставится на паузу (LOSS_TRANSIENT) чуть раньше, чем приходит PHONE_STATE.
     */
    @Volatile
    var lastPlayingAtMs: Long = 0L
        private set

    /** Отметить играющий пакет (MediaMonitor сам и WheelMedia при опросе сессий). */
    fun notePlaying(pkg: String?) {
        if (!pkg.isNullOrBlank()) {
            lastPlayingPackage = pkg
            lastPlayingAtMs = SystemClock.elapsedRealtime()
            val now = System.currentTimeMillis()
            if (LastPlayer.shouldSave(saved, pkg, now)) {
                val s = LastPlayer.Saved(pkg, now)
                saved = s
                appCtx?.let { LastPlayer.save(it, s) }
            }
        }
    }

    /**
     * Когда пакет последний раз **начал** играть (фронт «не играл → PLAYING», `elapsedRealtime`).
     * В отличие от [lastPlayingPackage] не перезаписывается обновлениями сессии, которая залипла в
     * PLAYING (BT-приёмник/ЯМ после потери фокуса): руль выбирает играющий поток по свежести фронта.
     */
    private val startedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 0 — фронта не видели (сессия уже играла, когда EvoDeck на неё подписался). */
    fun playingSince(pkg: String?): Long = pkg?.let { startedAt[it] } ?: 0L

    /** Отметить, что пакет только что заиграл (команда руля или фронт в сессии). */
    fun noteStarted(pkg: String?) {
        if (!pkg.isNullOrBlank()) startedAt[pkg] = SystemClock.elapsedRealtime()
    }

    /** Запись прошлого запуска процесса, см. [LastPlayer]. */
    @Volatile
    private var saved: LastPlayer.Saved? = null

    /** Кого продолжать по «играть»: игравший в этом процессе, иначе свежая запись; null — неизвестно. */
    fun resumePackage(): String? = lastPlayingPackage ?: LastPlayer.fresh(saved, System.currentTimeMillis())

    private var appCtx: Context? = null

    /**
     * Кому нужно наблюдение за сессиями. Служба доступа к уведомлениям держит его, пока жив процесс
     * ([MediaListenerService]): уход главного экрана не должен гасить «последний игравший» и [CallResume].
     */
    @Volatile
    private var owners = FeedOwners()

    const val OWNER_LISTENER = "listener"
    const val OWNER_HOME = "home"
    const val OWNER_CLUSTER = "cluster"

    private var controller: MediaController? = null
    private var callback: MediaController.Callback? = null
    private var sessionsListener: MediaSessionManager.OnActiveSessionsChangedListener? = null

    /**
     * Остальные активные сессии. Система сообщает о появлении и закрытии сессий, но не о том, что
     * заиграла уже существующая: при смене ЯМ → Кинопоиск [lastPlayingPackage] оставался бы на ЯМ, и
     * [CallResume] с рулём продолжали бы не тот плеер.
     */
    private val watched = HashMap<MediaSession.Token, Pair<MediaController, MediaController.Callback>>()

    /** Обложки из URI: ограниченный кэш, чтобы не декодировать поток на каждый апдейт. */
    private val artCache = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** Иконки приложений-источников: маленькие, поэтому по количеству. */
    private val iconCache = LruCache<String, Bitmap>(32)

    /** Подписи приложений кэшируем навсегда: PackageManager не такой дешёвый. */
    private val labelCache = HashMap<String, String>()

    fun start(ctx: Context, owner: String) {
        owners = owners.add(owner)
        val app = ctx.applicationContext
        appCtx = app
        if (saved == null) saved = LastPlayer.load(app)
        // Продолжение плеера после звонка (идемпотентно, только основной процесс).
        runCatching { CallResume.start(app) }
        if (!hasAccess(app)) {
            _state.value = State(hasAccess = false)
            return
        }
        _state.value = _state.value.copy(hasAccess = true)
        // Служба уже подключена — просить систему о переподключении незачем.
        if (owner != OWNER_LISTENER) runCatching {
            NotificationListenerServiceBridge.requestRebind(app)
        }
        refresh()
    }

    /** Отпустить наблюдение; снимается, только когда не осталось держателей. */
    fun stop(owner: String) {
        owners = owners.remove(owner)
        if (owners.wanted) return
        unwatchAll()
        unbind()
        runCatching {
            val ctx = appCtx ?: return
            val mgr = ctx.getSystemService(MediaSessionManager::class.java)
            sessionsListener?.let { mgr?.removeOnActiveSessionsChangedListener(it) }
        }
        sessionsListener = null
        _state.value = State()
    }

    fun hasAccess(ctx: Context): Boolean = runCatching {
        val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners")
            ?: return false
        flat.split(':').any {
            ComponentName.unflattenFromString(it)?.packageName == ctx.packageName
        }
    }.getOrDefault(false)

    /** Контекст службы: процесс мог подняться без главного экрана (загрузка, LMK, обновление). */
    internal fun onListenerConnected(ctx: Context) = start(ctx, OWNER_LISTENER)

    internal fun onListenerDisconnected() {
        unwatchAll()
        unbind()
        _state.value = State(hasAccess = hasAccess(appCtx ?: return))
    }

    private fun refresh() {
        val ctx = appCtx ?: return
        runCatching {
            val mgr = ctx.getSystemService(MediaSessionManager::class.java) ?: return
            val comp = ComponentName(ctx, MediaListenerService::class.java)
            if (sessionsListener == null) {
                val l = MediaSessionManager.OnActiveSessionsChangedListener { list ->
                    watchAll(list)
                    bind(best(list))
                }
                sessionsListener = l
                mgr.addOnActiveSessionsChangedListener(l, comp, Handler(Looper.getMainLooper()))
            }
            val list = mgr.getActiveSessions(comp)
            watchAll(list)
            bind(best(list))
        }.onFailure {
            _state.value = _state.value.copy(hasAccess = hasAccess(ctx))
        }
    }

    private fun best(list: List<MediaController>?): MediaController? {
        val all = list.orEmpty()
        return all.getOrNull(
            MediaPick.index(
                all.map { MediaPick.Session(it.packageName, it.playbackState?.state, it.metadata != null) },
                resumePackage()
            )
        )
    }

    private fun watchAll(list: List<MediaController>?) {
        val now = list.orEmpty().associateBy { it.sessionToken }
        // Первый снимок (старт процесса): кто когда заиграл — неизвестно, фронт не ставим.
        val initial = !watchedOnce
        watchedOnce = true
        for (t in watched.keys - now.keys) {
            watched.remove(t)?.let { (c, cb) -> runCatching { c.unregisterCallback(cb) } }
        }
        for ((t, c) in now) {
            if (t in watched) continue
            val edge = PlayingEdge(c.playbackState?.state)
            if (edge.playing) {
                notePlaying(c.packageName)
                // Новая сессия появилась уже играющей (StreamTube создаёт её вместе с запуском ролика).
                if (!initial) noteStarted(c.packageName)
            }
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    val was = edge.playing
                    if (edge.touches(state?.state)) notePlaying(c.packageName)
                    if (!was && edge.playing) noteStarted(c.packageName)
                    // Заиграл другой плеер, а привязанный молчит — показываем и ведём играющий.
                    if (edge.playing && controller?.sessionToken != t &&
                        controller?.playbackState?.state != PlaybackState.STATE_PLAYING
                    ) bind(c)
                }
            }
            runCatching {
                c.registerCallback(cb, Handler(Looper.getMainLooper()))
                watched[t] = c to cb
            }
        }
    }

    /** Был ли уже первый снимок сессий (см. [watchAll]). */
    private var watchedOnce = false

    private fun unwatchAll() {
        watched.values.forEach { (c, cb) -> runCatching { c.unregisterCallback(cb) } }
        watched.clear()
        watchedOnce = false
    }

    private fun bind(c: MediaController?) {
        if (c?.sessionToken == controller?.sessionToken) {
            if (c != null) update(c)
            return
        }
        unbind()
        controller = c ?: run {
            _state.value = _state.value.copy(
                title = null, artist = null, album = null, art = null,
                playing = false, packageName = null,
                durationMs = 0L, positionMs = 0L,
                positionAtElapsed = 0L, positionAtWall = 0L,
                canSkipNext = false, canSkipPrevious = false
            )
            return
        }
        val cb = object : MediaController.Callback() {
            override fun onMetadataChanged(metadata: MediaMetadata?) = update(c)
            override fun onPlaybackStateChanged(state: PlaybackState?) = update(c)
            override fun onSessionDestroyed() = refresh()
        }
        callback = cb
        c.registerCallback(cb, Handler(Looper.getMainLooper()))
        update(c)
    }

    private fun unbind() {
        val c = controller
        val cb = callback
        if (c != null && cb != null) runCatching { c.unregisterCallback(cb) }
        controller = null
        callback = null
    }

    private fun update(c: MediaController) {
        val m = c.metadata
        val ps = c.playbackState
        val actions = ps?.actions ?: 0L
        val durationMs = m?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
        val playing = ps?.state == PlaybackState.STATE_PLAYING
        val rawPosition = ps?.position?.coerceAtLeast(0L) ?: 0L
        if (playing) {
            notePlaying(c.packageName)
        } else if (_state.value.playing && _state.value.packageName == c.packageName) {
            // Только что встал на паузу: запомнить момент (см. lastPlayingAtMs).
            notePlaying(c.packageName)
        }

        // Сессия отдаёт позицию вместе с меткой последнего обновления (elapsedRealtime).
        // Если метка свежая, считаем сэмпл от неё: экстраполяция точнее, чем от now.
        val now = SystemClock.elapsedRealtime()
        val stamp = ps?.lastPositionUpdateTime ?: 0L
        val baseWall = if (playing && stamp > 0L && stamp <= now) stamp else now

        _state.value = State(
            title = m?.getString(MediaMetadata.METADATA_KEY_TITLE),
            artist = m?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: m?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            album = m?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            art = resolveArt(m),
            playing = playing,
            packageName = c.packageName,
            hasAccess = true,
            durationMs = durationMs,
            positionMs = advancePosition(rawPosition, now - baseWall, playing, durationMs),
            positionAtElapsed = rawPosition,
            positionAtWall = baseWall,
            canSkipNext = actions and PlaybackState.ACTION_SKIP_TO_NEXT != 0L,
            canSkipPrevious = actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS != 0L
        )
        // Обложка трека на приборке (свой слой EvoDeck): новый трек локального плеера ->
        // убедиться, что карточка поднята. Только основной процесс; частоту ограничивает CoverBridge.
        appCtx?.let { ctx -> runCatching { CoverBridge.onMedia(ctx, c.packageName, _state.value.title, playing) } }
    }

    /**
     * Play/pause. Пауза — через активную сессию. Play — через [MediaStarter]:
     * сессия, если она есть, иначе подъём плеера без UI (MediaBrowser / медиа-кнопка),
     * потому что Яндекс Музыка после холодного старта игнорирует play() без сессии.
     */
    fun toggle() {
        MediaSkip.invalidate()
        MediaStarter.cancel()
        CallResume.onUserToggle()
        val c = controller
        if (_state.value.playing && c != null) {
            runCatching { c.transportControls.pause() }
            return
        }
        val ctx = appCtx ?: run {
            runCatching { c?.transportControls?.play() }
            return
        }
        // null → MediaStarter сам выберет Яндекс Музыку Lite или полную версию.
        MediaStarter.play(ctx, _state.value.packageName ?: resumePackage()?.takeIf { MediaStarter.canStart(ctx, it) })
    }

    /** Запустить воспроизведение (по умолчанию — Яндекс Музыка / Lite), не открывая приложение. */
    fun startPlayback(ctx: Context, pkg: String? = null) {
        MediaStarter.play(ctx, pkg ?: _state.value.packageName)
    }

    /** Есть ли привязанная сессия этого пакета. */
    internal fun hasSessionFor(pkg: String): Boolean =
        controller?.packageName == pkg || appCtx?.let { sessionOf(it, pkg) } != null

    /** play() в активную сессию пакета; false — сессии нет. */
    internal fun sessionPlay(pkg: String): Boolean {
        val c = controller?.takeIf { it.packageName == pkg } ?: appCtx?.let { sessionOf(it, pkg) } ?: return false
        c.transportControls.play()
        return true
    }

    private fun sessionOf(ctx: Context, pkg: String): MediaController? =
        sessions(ctx).firstOrNull { it.packageName == pkg }

    /** Сессия пакета есть? и её состояние (`state` null — плеер его не заявил). */
    internal data class PkgSession(
        val present: Boolean, val state: Int?, val describe: String, val positionMs: Long? = null
    )

    internal fun pkgSession(ctx: Context, pkg: String): PkgSession {
        val c = sessionOf(ctx, pkg) ?: return PkgSession(false, null, "сессии нет")
        val ps = runCatching { c.playbackState }.getOrNull()
        return PkgSession(
            true, ps?.state,
            "state=${ps?.state ?: "-"} actions=0x${java.lang.Long.toHexString(ps?.actions ?: 0L)}" +
                " pos=${ps?.position ?: "-"}" +
                (ps?.errorMessage?.let { " err=${it.toString().take(60)}" } ?: ""),
            ps?.position
        )
    }

    /** Клавиша PLAY в сессию ровно этого пакета: часть плееров отвечает только на неё. */
    internal fun buttonPlay(ctx: Context, pkg: String): Boolean {
        val c = sessionOf(ctx, pkg) ?: return false
        val down = c.dispatchMediaButtonEvent(
            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, MediaStartPlan.KEY_CODE)
        )
        c.dispatchMediaButtonEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, MediaStartPlan.KEY_CODE))
        return down
    }

    private fun sessions(ctx: Context): List<MediaController> = runCatching {
        val mgr = ctx.getSystemService(MediaSessionManager::class.java) ?: return emptyList()
        mgr.getActiveSessions(ComponentName(ctx, MediaListenerService::class.java))
    }.getOrDefault(emptyList())

    /** Живые сессии всех плееров; без доступа к уведомлениям — пусто. */
    internal fun controllers(ctx: Context): List<MediaController> = sessions(ctx)

    /** Пакет любой играющей сейчас сессии (не только привязанной); null — ничего не играет. */
    internal fun playingPackage(ctx: Context): String? =
        sessions(ctx).firstOrNull {
            runCatching { it.playbackState?.state == PlaybackState.STATE_PLAYING }.getOrDefault(false)
        }?.packageName

    /** play() в сессию ровно этого пакета (среди всех активных); false — сессии нет. */
    internal fun playPackage(ctx: Context, pkg: String): Boolean {
        val c = sessions(ctx).firstOrNull { it.packageName == pkg } ?: return false
        c.transportControls.play()
        return true
    }

    /**
     * pause() и сразу play() в сессию ровно этого пакета. Для плеера, который заявляет PAUSED, но «играть» для
     * себя уже считает включённым: повторный play() для него ничего не меняет, а pause() это намерение снимает.
     * Последняя команда — play(), второго звука не будет; не на паузе — только play().
     */
    internal fun resetPlay(ctx: Context, pkg: String): Boolean {
        val c = sessionOf(ctx, pkg) ?: return false
        if (c.playbackState?.state == PlaybackState.STATE_PAUSED) c.transportControls.pause()
        c.transportControls.play()
        return true
    }

    /** Следующий трек в привязанной сессии; false — сессии нет. См. [MediaSkip]. */
    fun next(): Boolean = controller?.let { MediaSkip.skip(it, forward = true) } ?: false

    /** Предыдущий трек в привязанной сессии; false — сессии нет. */
    fun previous(): Boolean = controller?.let { MediaSkip.skip(it, forward = false) } ?: false

    fun seekTo(ms: Long) {
        val target = ms.coerceAtLeast(0L)
        runCatching { controller?.transportControls?.seekTo(target) }
        // Колбэк сессии придёт не мгновенно — сдвигаем локальный сэмпл сами,
        // иначе ползунок на секунду отпрыгнет назад.
        _state.value = _state.value.copy(
            positionMs = target,
            positionAtElapsed = target,
            positionAtWall = SystemClock.elapsedRealtime()
        )
    }

    /**
     * Имя приложения-источника (PackageManager). Если пакет неизвестен или скрыт
     * от запросов — [SOURCE_FALLBACK]. Результат кэшируется по пакету.
     */
    fun sourceLabel(pkg: String? = _state.value.packageName): String {
        val ctx = appCtx ?: return SOURCE_FALLBACK
        val p = pkg?.takeIf { it.isNotBlank() } ?: return SOURCE_FALLBACK
        labelCache[p]?.let { return it }
        val label = runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: SOURCE_FALLBACK
        labelCache[p] = label
        return label
    }

    /**
     * Иконка приложения-источника, приведённая к Bitmap (для Compose Image).
     * null — если пакет недоступен; вызывающий показывает заглушку.
     */
    fun sourceIcon(pkg: String? = _state.value.packageName): Bitmap? {
        val ctx = appCtx ?: return null
        val p = pkg?.takeIf { it.isNotBlank() } ?: return null
        iconCache.get(p)?.let { return it }
        return runCatching {
            val drawable = ctx.packageManager.getApplicationIcon(p)
            val sizePx = 96
            Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888).also { bmp ->
                val canvas = Canvas(bmp)
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(canvas)
            }
        }.getOrNull()?.also { iconCache.put(p, it) }
    }

    /** Декодирование обложек из URI — вне главного потока (колбэки сессии не блокируем). */
    private val artScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** URI, которые не декодировались: повторно не пробуем (до вытеснения из LRU). */
    private val failedArt = BoundedLruSet(MediaArt.FAILED_CAPACITY)

    /** URI, которые декодируются прямо сейчас. */
    private val loadingArt = HashSet<String>()

    /** URI обложки текущего трека; пришедший поздно результат для другого трека отбрасываем. */
    @Volatile
    private var currentArtUri: String? = null

    /**
     * Обложка: сначала встроенная в метаданные, затем кэш по URI. Промах кэша —
     * асинхронное декодирование в IO с даунсэмплом до [MediaArt.TARGET_PX];
     * готовая картинка подставляется в state из главного потока.
     */
    private fun resolveArt(m: MediaMetadata?): Bitmap? {
        currentArtUri = null
        if (m == null) return null
        m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)?.let { return it }
        m.getBitmap(MediaMetadata.METADATA_KEY_ART)?.let { return it }
        // Некоторые плееры кладут картинку только в DISPLAY_ICON / description.iconBitmap
        // (что отдаёт Yandex Music Lite — на машине не проверено).
        m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)?.let { return it }
        runCatching { m.description?.iconBitmap }.getOrNull()?.let { return it }
        val uri = MediaArt.pickUri(
            listOf(
                m.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
                m.getString(MediaMetadata.METADATA_KEY_ART_URI),
                m.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI),
                runCatching { m.description?.iconUri?.toString() }.getOrNull()
            )
        ) ?: return null
        currentArtUri = uri
        val key = "uri:$uri"
        artCache.get(key)?.let { return it }
        if (uri in failedArt) return null
        requestArt(uri)
        return null
    }

    private fun requestArt(uri: String) {
        val ctx = appCtx ?: return
        synchronized(loadingArt) { if (!loadingArt.add(uri)) return }
        artScope.launch {
            val bmp = try {
                decodeArt(ctx, uri)
            } finally {
                synchronized(loadingArt) { loadingArt.remove(uri) }
            }
            if (bmp == null) {
                failedArt.add(uri)
                return@launch
            }
            artCache.put("uri:$uri", bmp)
            mainHandler.post {
                if (currentArtUri == uri && controller != null) {
                    _state.value = _state.value.copy(art = bmp)
                }
            }
        }
    }

    /**
     * Два прохода: размеры (inJustDecodeBounds), затем декод с inSampleSize.
     * http(s) — скачиваем в память с таймаутом и лимитом (ContentResolver их не открывает).
     */
    private fun decodeArt(ctx: Context, uri: String): Bitmap? =
        if (MediaArt.isRemote(uri)) decodeRemoteArt(uri) else decodeLocalArt(ctx, uri)

    private fun decodeRemoteArt(uri: String): Bitmap? = runCatching {
        val conn = (java.net.URL(uri).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = MediaArt.NET_TIMEOUT_MS
            readTimeout = MediaArt.NET_TIMEOUT_MS
            instanceFollowRedirects = true
        }
        val bytes = try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MediaArt.NET_MAX_BYTES) return@runCatching null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = MediaArt.sampleSize(bounds.outWidth, bounds.outHeight)
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull()

    private fun decodeLocalArt(ctx: Context, uri: String): Bitmap? = runCatching {
        val u = android.net.Uri.parse(uri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = MediaArt.sampleSize(bounds.outWidth, bounds.outHeight)
        }
        ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }.getOrNull()
}

/** Какую сессию показывать и вести виджету. Чистая логика, JVM-тесты. */
internal object MediaPick {
    data class Session(val pkg: String?, val state: Int?, val hasMetadata: Boolean)

    /**
     * Играющая → игравшая последней (даже если система ставит выше Яндекс Музыку на паузе) → с
     * метаданными → любая; -1 — сессий нет.
     */
    fun index(list: List<Session>, last: String?): Int {
        list.indexOfFirst { it.state == PlaybackState.STATE_PLAYING }.let { if (it >= 0) return it }
        if (last != null) list.indexOfFirst {
            it.pkg == last && it.state != null && it.state != PlaybackState.STATE_NONE &&
                it.state != PlaybackState.STATE_ERROR
        }.let { if (it >= 0) return it }
        list.indexOfFirst { it.hasMetadata }.let { if (it >= 0) return it }
        return if (list.isEmpty()) -1 else 0
    }
}

/** Играет ли сессия и когда это отметить: пока играет и в момент остановки. Чистая логика. */
internal class PlayingEdge(state: Int?) {
    var playing: Boolean = state == PlaybackState.STATE_PLAYING
        private set

    /** Новое состояние; true — отметить пакет игравшим сейчас. */
    fun touches(state: Int?): Boolean {
        val was = playing
        playing = state == PlaybackState.STATE_PLAYING
        return playing || was
    }
}

/**
 * Позиция воспроизведения с экстраполяцией — чистая функция (тестируется на JVM).
 *
 * @param baseMs позиция на момент сэмпла
 * @param elapsedMs сколько миллисекунд прошло с момента сэмпла
 * @param playing продолжает ли трек играть (иначе позиция «замораживается»)
 * @param durationMs длительность трека; 0 — неизвестна, сверху не ограничиваем
 */
fun advancePosition(baseMs: Long, elapsedMs: Long, playing: Boolean, durationMs: Long): Long {
    val base = baseMs.coerceAtLeast(0L)
    val raw = if (playing) base + elapsedMs.coerceAtLeast(0L) else base
    return if (durationMs > 0L) raw.coerceIn(0L, durationMs) else raw
}

/** Мост, чтобы не тянуть NotificationListenerService в объект. */
internal object NotificationListenerServiceBridge {
    fun requestRebind(ctx: Context) {
        runCatching {
            android.service.notification.NotificationListenerService.requestRebind(
                ComponentName(ctx, MediaListenerService::class.java)
            )
        }
    }
}
