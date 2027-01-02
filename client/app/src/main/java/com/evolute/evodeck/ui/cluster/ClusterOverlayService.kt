package com.evolute.evodeck.ui.cluster

import android.app.AppOpsManager
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.util.Log
import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.VehicleBus
import com.evolute.evodeck.core.navi.NaviMonitor
import com.evolute.evodeck.core.climate.ClimateCalibrationStore
import com.evolute.evodeck.core.cluster.media.CoverLayerPolicy
import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.layout.ZoneValidator
import com.evolute.evodeck.profile.ProfileStore

/**
 * Постоянный слой приборки: отдельное окно на каждый виджет раскладки профиля.
 * Окна не фокусируются и не принимают касания: фокус и кнопки руля остаются на главном экране.
 * Сторож в :guard следит именно за процессом :cluster.
 */
class ClusterOverlayService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private val views = mutableListOf<View>()
    private val cards = mutableMapOf<String, ClusterCardView>()
    private var displayListener: DisplayManager.DisplayListener? = null
    private var clusterDisplayId = Display.DEFAULT_DISPLAY
    private var appOpsWatcher: AppOpsManager.OnOpChangedListener? = null
    private var guard: Messenger? = null
    /** Сколько раз подряд сторож не привязался вовремя. */
    private var guardTries = 0
    /** Привязка к сторожу не завершилась за отведённое время — слой без сторожа не оставляем. */
    private val bindTimeout = Runnable {
        if (!ending && guard == null) {
            guardTries++
            val retry = ClusterLayerPolicy.retryGuard(guardTries)
            Log.w(TAG, "guard bind timeout, try $guardTries, ${if (retry) "retry" else "give up"}")
            if (retry) suspendLayer("guard is not ready") else teardown()
        }
    }
    private val climateCal by lazy { ClimateCalibrationStore(this) }
    @Volatile private var ending = false
    @Volatile private var busFrame: VehicleBus.Frame? = null
    private var vehicleSub: AutoCloseable? = null
    /** До какого uptime повторяем показ, пока дисплей приборки не готов; 0 — повторов нет. */
    private var showRetryUntil = 0L
    /** Единственная цепочка повторов: новый запуск заменяет прежний отложенный проход. */
    private val showRetry = Runnable { if (!ending) startLayer(null) }
    /** Дисплей приборки выключился: окон нет, сервис ждёт его возврата (см. [suspendLayer]). */
    private var suspended = false
    private val resumeLayer = Runnable {
        if (!ending && suspended && findClusterDisplay() != null) {
            Log.i(TAG, "layer resumed")
            startLayer(null)
        }
    }
    /** Слой пережил первые минуты: следующий ребут не считаем его виной. */
    private val markStable = Runnable { ClusterSafety.markStable(this) }
    /** [ClusterSafety.begin] уже отметил сессию этого экземпляра сервиса. */
    private var safetyBegan = false
    /** Тема слоя (палитра фона, панели и акцентов карточек), см. [ClusterSkin]. */
    private var skin: ClusterSkin = ClusterSkin.DEFAULT
    /** id темы из последнего Intent (main-процесс читает prefs без кэша :cluster). */
    private var skinFromIntent: String? = null
    /** Режим «только обложка трека» (тумблер cluster_cover при выключенном слое). */
    private var mediaOnly = false

    /** Период обновления слоя: 0,25 с, как и поток EvoCar/шина. */
    private val updater = object : Runnable {
        override fun run() {
            updateCallVisibility()
            updateFromVehicle()
            handler.postDelayed(this, 250L)
        }
    }
    private var hiddenForCall = false

    private fun isInCall(): Boolean = ClusterLayerPolicy.inCall(
        getSystemService(AudioManager::class.java)?.mode ?: AudioManager.MODE_NORMAL
    )

    /**
     * Во время вызова (в т.ч. входящего, пока телефон звонит) штатный экран звонка занимает
     * зону MEDIA — окна EvoDeck скрываем, после завершения звонка возвращаем.
     */
    private fun updateCallVisibility() {
        val inCall = isInCall()
        // В звонке не закрываем штатную зону STOCK_CALL фоном — иначе скроем экран звонка.
        views.filterIsInstance<ClusterBackdropView>().forEach {
            val cover = ClusterLayerPolicy.coverCallZone(inCall)
            if (it.coverCallZone != cover) {
                it.coverCallZone = cover
                it.invalidate()
            }
        }
        if (inCall == hiddenForCall) return
        hiddenForCall = inCall
        val vis = if (inCall) View.GONE else View.VISIBLE
        views.forEach { runCatching { if (it !is ClusterBackdropView) it.visibility = vis } }
        Log.i(TAG, "call=$inCall -> layer ${if (inCall) "hidden" else "visible"}")
    }

    private val guardConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (suspended) return
            if (service == null) { teardown(); return }
            handler.removeCallbacks(bindTimeout)
            val m = Messenger(service)
            guard = m
            guardTries = 0
            runCatching {
                // Смерть сторожа, которого мы уже отпустили (suspendLayer), — не сбой.
                service.linkToDeath({ handler.post { if (guard === m) teardown() } }, 0)
            }.onFailure { teardown(); return }
            handler.removeCallbacks(beat)
            handler.post(beat)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            if (suspended) return
            guard = null
            teardown()
        }

        override fun onBindingDied(name: ComponentName?) {
            if (suspended) return
            guard = null
            teardown()
        }

        override fun onNullBinding(name: ComponentName?) {
            if (suspended) return
            guard = null
            teardown()
        }
    }

    private val beat = object : Runnable {
        override fun run() {
            val m = guard ?: return
            runCatching {
                m.send(Message.obtain(null, ClusterGuardService.MSG_BEAT, Process.myPid(), 0))
            }.onFailure { teardown(); return }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = startLayer(intent)

    /**
     * Один проход установки слоя. После ребута дисплей приборки поднимается не сразу,
     * поэтому неудачный `show` повторяется, а не гасит сервис навсегда.
     */
    private fun startLayer(intent: Intent?): Int {
        // Режим «только обложка» (тумблер cluster_cover при выключенном слое) задаёт Intent;
        // повтор startLayer(null) после неготового дисплея сохраняет текущий режим.
        val wasMediaOnly = mediaOnly
        if (intent != null) mediaOnly = intent.getBooleanExtra(EXTRA_MEDIA_ONLY, false)
        handler.removeCallbacks(showRetry)
        // Блокировка после падений/ребутов: запуск из UI снимает её заранее (start(manual)),
        // все остальные пути (возврат после ребута, adb) обязаны её уважать.
        if (views.isEmpty() && ClusterSafety.isBlocked(this)) {
            Log.w(TAG, "layer is blocked after crashes/reboots")
            stopSelf()
            return START_NOT_STICKY
        }
        // Любой запуск всего слоя — намерение пользователя: после ребута поднимем снова.
        // «Только обложка» флаг слоя не ставит: её возвращает тумблер, а не `enabled`.
        if (!mediaOnly) setEnabled(this, true)
        intent?.getStringExtra(EXTRA_SKIN)?.let { skinFromIntent = ClusterSkin.normalizeId(it) }
        // Триггер для стенда и внешних интеграций: режим приборки «сцена/карта».
        // `am start-foreground-service ... --ez cluster_map true` (или false).
        if (intent?.hasExtra(EXTRA_CLUSTER_MAP) == true) {
            val map = intent.getBooleanExtra(EXTRA_CLUSTER_MAP, true)
            Log.i(TAG, "cluster_map=$map -> ClusterMode")
            com.evolute.evodeck.core.cluster.ClusterMode.setMapMode(this, map) { ok ->
                Log.i(TAG, "cluster_map=$map ok=$ok")
            }
        }
        // Слой уже показан? Это не только `views`: в раскладке «только медиа» окон
        val action = ClusterLayerPolicy.onStart(
            showing = ClusterLayerPolicy.shown(views.size),
            // Смена режима (весь слой ↔ только обложка) на живом слое — тоже reload.
            reload = intent?.getBooleanExtra(EXTRA_RELOAD, false) == true || wasMediaOnly != mediaOnly
        )
        if (action != ClusterLayerPolicy.Action.SHOW) {
            if (action == ClusterLayerPolicy.Action.RELOAD) {
                val all = layoutFrom(intent)
                val layout = all
                    .filter { it.enabled }
                    .filter { isSafe(it.rect) }
                when {
                    layout.isNotEmpty() -> reload(layout)
                    // Все виджеты отключены в редакторе (или обложка выключена в режиме
                    // «только обложка»): показывать нечего, слой снимается.
                    all.none { it.enabled } -> {
                        Log.w(TAG, "reload: all widgets disabled")
                        // Иначе HomeActivity.restoreFromUi поднимал бы пустой слой вхолостую.
                        if (!mediaOnly) setEnabled(this, false)
                        teardown()
                    }
                    else -> Log.w(TAG, "reload: no safe widgets")
                }
            } else {
                // Повторный старт не должен плодить окна и терять слушателей.
                Log.w(TAG, "already running")
            }
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT < 30) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!canOverlay()) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW not granted")
            stopSelf()
            return START_NOT_STICKY
        }
        val all = layoutFrom(intent)
        val widgets = all
            .filter { it.enabled }
            .filter { isSafe(it.rect) }
        if (widgets.isEmpty()) {
            Log.w(TAG, "no safe cluster widgets")
            // Все виджеты выключены: флаг слоя снимаем, иначе возврат из UI крутился бы вхолостую.
            if (!mediaOnly && all.none { it.enabled }) setEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        // Дисплей 1280×480 может быть ещё не готов (ребут, перезапуск QNX HMI). Сессию
        // безопасности до его появления не открываем: показывать нечего.
        if (findClusterDisplay() == null) {
            // Слой на паузе (дисплей выключен): без таймеров, возврат — по слушателю дисплея.
            if (!suspended) retryShow()
            return START_NOT_STICKY
        }
        ClusterSafety.setTarget(this, ClusterSafety.TARGET_CLUSTER)
        if (ClusterLayerPolicy.shouldBeginSafety(safetyBegan)) {
            if (!ClusterSafety.begin(this)) {
                stopSelf()
                return START_NOT_STICKY
            }
            safetyBegan = true
        }
        watchShutdown()
        // Приборка — всегда включённый экран, поэтому именно она держит поток данных
        // автомобиля живым: без него каждая карточка показывает «—». Только после проверок
        // раскладки, дисплея и сессии безопасности: отказ не должен оставлять поток жить.
        runCatching { VehicleGateway.start(this, persistent = false) }
        ensureBus()
        if (!show(widgets)) {
            retryShow()
            return START_NOT_STICKY
        }
        showRetryUntil = 0L
        suspended = false
        handler.removeCallbacks(resumeLayer)
        handler.removeCallbacks(markStable)
        handler.postDelayed(markStable, ClusterSafetyState.STABLE_MS)
        ClusterGuardService.start(this)
        val bound = runCatching {
            bindService(Intent(this, ClusterGuardService::class.java), guardConnection, BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) {
            teardown()
            return START_NOT_STICKY
        }
        handler.removeCallbacks(bindTimeout)
        handler.postDelayed(bindTimeout, BIND_TIMEOUT_MS)
        handler.removeCallbacks(beat)
        handler.removeCallbacks(updater)
        handler.post(updater)
        watchDisplay()
        watchAppOps()
        return START_NOT_STICKY
    }

    /**
     * Следующий проход через 2 с, всего до [SHOW_RETRY_MS] от первой неудачи. Срок считается
     * по времени, а не по числу проходов: одновременные onResume и отложенный повтор
     * HomeActivity иначе вдвое сокращали бы ожидание.
     */
    private fun retryShow() {
        if (ending) return
        val now = android.os.SystemClock.uptimeMillis()
        if (showRetryUntil == 0L) showRetryUntil = now + SHOW_RETRY_MS
        if (now < showRetryUntil) {
            handler.removeCallbacks(showRetry)
            handler.postDelayed(showRetry, 2_000)
            return
        }
        showRetryUntil = 0L
        // Слой уже показывался, дисплей лишь пропал: ждём события, а не гасим сервис.
        if (suspended) suspendLayer() else teardown()
    }

    /**
     * Дисплей приборки выключен или пропал (ACC off, перезапуск QNX HMI). Окна, поток данных и
     * сторож снимаются как при штатном закрытии, но сервис живёт и поднимает слой, когда
     * дисплей вернётся. Таймеров нет: только слушатель дисплея, ГУ не будим.
     *
     * Тот же путь — если сторож не поднялся вовремя ([bindTimeout]): дисплей на месте, и слой вернётся через [RESUME_DELAY_MS].
     */
    private fun suspendLayer(why: String = "cluster display is off") {
        if (ending) return
        Log.i(TAG, "$why: layer suspended")
        suspended = true
        handler.removeCallbacks(bindTimeout)
        handler.removeCallbacks(beat)
        handler.removeCallbacks(updater)
        handler.removeCallbacks(showRetry)
        vehicleSub?.close()
        vehicleSub = null
        handler.removeCallbacks(markStable)
        sendBye()
        val connected = guard != null
        guard = null
        ClusterSafety.endClean(this, safetyBegan)
        safetyBegan = false
        runCatching { unbindService(guardConnection) }
        ClusterGuardService.stop(this, connected)
        // Безусловно: на паузе сна поток стоит, но поднялся бы сам при пробуждении.
        runCatching { VehicleGateway.stop() }
        views.forEach { v -> runCatching { wm?.removeViewImmediate(v) } }
        if (views.any { it.isAttachedToWindow }) {
            // Окно не снялось — убираем его вместе с процессом, как раньше.
            teardown()
            return
        }
        views.clear()
        cards.clear()
        wm = null
        hiddenForCall = false
        watchDisplay()
        // Дисплей мог успеть вернуться, пока снимали окна.
        scheduleResume()
    }

    /** События дисплея идут пачкой — одна отложенная проверка на всех. */
    private fun scheduleResume() {
        handler.removeCallbacks(resumeLayer)
        handler.postDelayed(resumeLayer, RESUME_DELAY_MS)
    }

    override fun onDestroy() {
        // Отложенные повторы startLayer/beat/updater не должны ожить после destroy.
        vehicleSub?.close()
        vehicleSub = null
        handler.removeCallbacks(bindTimeout)
        handler.removeCallbacksAndMessages(null)
        if (!ending) {
            sendBye()
            // begin() отказал — счётчик падений должен пережить этот onDestroy.
            ClusterSafety.endClean(this, safetyBegan)
        }
        runCatching { unbindService(guardConnection) }
        val connected = guard != null
        guard = null
        displayListener?.let {
            runCatching { (getSystemService(DisplayManager::class.java)).unregisterDisplayListener(it) }
        }
        displayListener = null
        appOpsWatcher?.let {
            runCatching { (getSystemService(AppOpsManager::class.java)).stopWatchingMode(it) }
        }
        appOpsWatcher = null
        shutdownReceiver?.let { runCatching { unregisterReceiver(it) } }
        shutdownReceiver = null
        // «Стоп» в редакторе/stopService: поток EvoCar и feed-lock :cluster не должны пережить слой.
        runCatching { VehicleGateway.stop() }
        runCatching {
            views.forEach { wm?.removeViewImmediate(it) }
        }
        views.clear()
        cards.clear()
        wm = null
        if (ClusterSafety.lastBeat(this) != -1L) {
            ClusterSafety.endClean(this, safetyBegan)
        }
        ClusterGuardService.stop(this, connected)
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Проверенная раскладка из extras или из хранилища профиля, с учётом тумблера
     * «Обложка трека на приборке» ([CoverLayerPolicy]).
     */
    private fun layoutFrom(intent: Intent?): List<ClusterWidget> =
        CoverLayerPolicy.layerWidgets(rawLayoutFrom(intent), isCoverOn(this), mediaOnly)

    private fun rawLayoutFrom(intent: Intent?): List<ClusterWidget> {
        val profileId = intent?.getStringExtra(EXTRA_PROFILE)
        val layoutJson = intent?.getStringExtra(EXTRA_LAYOUT)
        if (layoutJson != null) {
            val parsed = ClusterLayoutStore.decode(layoutJson).orEmpty()
            val ok = ZoneValidator.validate(LayoutSpec.CLUSTER, parsed.map { it.placement() }).ok
            return if (ok) parsed else ClusterLayoutStore.defaults
        }
        return ClusterLayoutStore(this, profileId).load()
    }

    /** Меняет окна на месте, без остановки сервиса и сторожа. */
    private fun reload(layout: List<ClusterWidget>) {
        runCatching { views.forEach { wm?.removeViewImmediate(it) } }
        views.clear()
        cards.clear()
        if (!show(layout)) teardown()
        else updateFromVehicle()
    }

    private fun findClusterDisplay(): Display? =
        getSystemService(DisplayManager::class.java)?.displays?.firstOrNull {
            it.displayId != Display.DEFAULT_DISPLAY &&
                it.state == Display.STATE_ON &&
                (it.flags and Display.FLAG_PRIVATE) == 0 &&
                it.mode.physicalWidth == 1280 && it.mode.physicalHeight == 480
        }

    private fun show(widgets: List<ClusterWidget>): Boolean {
        val display = findClusterDisplay() ?: run {
            Log.w(TAG, "cluster display not found")
            return false
        }
        // Показ/перестройка посреди звонка: новые окна сразу скрыты, иначе они остались бы
        // поверх экрана звонка до его конца (updateCallVisibility реагирует на смену режима).
        hiddenForCall = isInCall()

        val winCtx = createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        val manager = winCtx.getSystemService(WindowManager::class.java) ?: return false
        clusterDisplayId = display.displayId
        skin = ClusterSkin.byId(skinFromIntent ?: skinId(this))

        // Фон приборки EvoDeck — опция, по умолчанию выключена: полноэкранное
        // непрозрачное окно закрывало Android-окна дисплея приборки (карту навигатора,
        // медиа), см. docs/CLUSTER-EDITOR.md. Если включён — с прозрачными «окнами»
        // над картой и медиа/звонком (ClusterBackdropSpec.HOLES).
        if (isBackdropEnabled(this)) runCatching {
            val screenW = display.mode?.physicalWidth?.takeIf { it > 0 } ?: LayoutSpec.CLUSTER.width
            val screenH = display.mode?.physicalHeight?.takeIf { it > 0 } ?: LayoutSpec.CLUSTER.height
            val lp = WindowManager.LayoutParams(
                screenW, screenH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                title = "EvoDeck/cluster/background"
                windowAnimations = 0
            }
            val bg = ClusterBackdropView(winCtx, skin)
            bg.coverCallZone = ClusterLayerPolicy.coverCallZone(hiddenForCall)
            manager.addView(bg, lp)
            views += bg
        }.onFailure { Log.w(TAG, "background failed: ${it.message}") }

        val sc = scale(this)
        var added = 0
        widgets.forEach { widget ->
            // Устаревший виджет MEDIA из старых раскладок не рисуется.
            if (widget.kind == ClusterWidget.Kind.MEDIA) return@forEach
            // Итог = rect × общий размер × свой размер виджета, сдвинутый внутрь экрана.
            val sr = ClusterScale.effective(widget.rect, sc, widget.scale)
            val r = android.graphics.Rect(sr.left, sr.top, sr.right, sr.bottom)
            // Карточка размером ровно с окно: за прямоугольник виджета ничего не выходит.
            val v = ClusterCardView(winCtx, widget.kind, widget.animated, skin)
            cards[widget.id] = v
            if (hiddenForCall) v.visibility = View.GONE
            val lp = WindowManager.LayoutParams(
                r.width(), r.height(),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = r.left
                y = r.top
                title = "EvoDeck/cluster/${widget.id}"
                windowAnimations = 0
            }
            runCatching {
                manager.addView(v, lp)
                views += v
                added++
            }.onFailure {
                cards.remove(widget.id)
                Log.e(TAG, "addView ${widget.id} failed: ${it.message}")
            }
        }

        wm = manager
        val ok = ClusterLayerPolicy.afterShow(added)
        if (!ok) {
            // Не оставлять одно фоновое окно: иначе следующий startLayer решит,
            // что слой уже показан, и перестанет повторять попытки.
            runCatching { views.forEach { manager.removeViewImmediate(it) } }
            views.clear()
            cards.clear()
        }
        return ok
    }

    private fun ensureBus() {
        if (vehicleSub != null) return
        vehicleSub = VehicleBus.subscribe { f -> busFrame = f }
    }

    private fun updateFromVehicle() {
        if (cards.isEmpty()) return
        val time = java.time.LocalTime.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        val f = busFrame
        val now = SystemClock.elapsedRealtime()
        val fresh = f != null && now - f.receivedAtMs in 0..6_000L
        val data = f?.json?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
        // Свежий кадр из другого процесса: поток ведёт UI/другой владелец — свой не поднимаем.
        // Нет свежих кадров — :cluster забирает поток сам.
        val otherOwner = fresh && f != null && !VehicleBus.isOwnFrame(f)
        val uiWanted = VehicleGateway.isUiWantedFresh()
        if (otherOwner || uiWanted) {
            if (VehicleGateway.isRunning) runCatching { VehicleGateway.stop() }
        } else if (!fresh) {
            runCatching { VehicleGateway.start(this, persistent = false) }
        }
        val frame = frame(fresh, data, time, f?.receivedAtMs, f?.seq ?: 0L)
        cards.values.forEach { it.content = ClusterCardContent.of(it.content.kind, frame) }
    }

    /** Кадр данных из RAM-шины. Нет ключа — null («—»), значения не подставляем. */
    private fun frame(fresh: Boolean, data: org.json.JSONObject?, time: String, receivedAtMs: Long? = null, sourceSeq: Long = 0L): ClusterData {
        val navi = if (cards.values.any { it.content.kind == ClusterWidget.Kind.CAMERA }) naviTexts(NaviMonitor.read(this))
        else listOf(ClusterCardText.NONE)
        if (!fresh || data == null) return ClusterData(
            time = time, navi = navi, brake = BrakeFrame.card(false) { null }
        )
        val speed = data.optInt("speed", -1).takeIf { it >= 0 }
        val ts = data.optLong("ts", 0L)
        val ageMs = receivedAtMs?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
        return ClusterData(
            fresh = true,
            sourceAgeMs = ageMs,
            sourceTimeMs = ts.takeIf { it > 0L },
            sourceSeq = sourceSeq,
            time = time,
            navi = navi,
            speed = speed,
            gear = GearMapper.label(optNum(data, "gearSel")?.toInt(), optNum(data, "reverse")?.toInt()),
            gearKnown = GearMapper.known(optNum(data, "gearSel")?.toInt(), optNum(data, "reverse")?.toInt()),
            // `power` пишется всегда (0.0 без сигнала), `batt` — только когда мощность посчитана.
            // Старый формат без `raw` — по `power`.
            powerKw = if (data.has("raw")) optNum(data, "batt") else optNum(data, "power"),
            soc = signal(data, "soc", "0x21600102"),
            cabinC = signal(data, "batteryTemp", "0x216004b0")?.let { climateCal.get().apply(it) },
            voltage = optNum(data, "voltage"),
            climateC = optNum(data, "climate"),
            range = rangeOf(data),
            fuel = RangeSignals.fuelPct(optNum(data, "fuel")),
            engineRpm = optNum(data, "engineRpm"),
            rpmProven = rpmProven(data),
            coolant = optNum(data, "coolant"),
            brake = BrakeFrame.card(true, data::opt),
            brakePedal = Tachometer.flag(data.opt("brake")),
            doors = doorsOf(data),
            moving = DoorStatus.moving(speed)
        )
    }

    /** `doors` из vehicle.json: только присутствующие ключи; пусто — null. */
    private fun doorsOf(o: org.json.JSONObject): com.evolute.evodeck.core.DoorState? {
        val d = o.optJSONObject("doors") ?: return null
        val keys = HashMap<String, Int>()
        d.keys().forEach { k -> if (d.has(k)) keys[k] = d.optInt(k, 0) }
        return com.evolute.evodeck.core.DoorSignals.fromKeys(keys).takeIf { it.hasData }
    }

    /** Камера: «320 м · ≤ 60», в узкой карточке — одно расстояние. */
    private fun naviTexts(s: NaviMonitor.State?): List<String> {
        val limit = s?.limit?.takeIf { it.isNotBlank() }?.let { "≤ $it" }
        val text = when {
            s == null || !s.hasAny -> null
            s.hasCamera -> {
                val distance = s.distance?.takeIf { it.isNotBlank() }
                return listOfNotNull(listOfNotNull(distance, limit).joinToString(" · ").ifBlank { "камера" }, distance).distinct()
            }
            else -> limit ?: s.current?.takeIf { it.isNotBlank() }
        }
        return listOf(text ?: ClusterCardText.NONE)
    }

    private fun optNum(o: org.json.JSONObject, key: String): Double? =
        if (o.has(key)) o.optDouble(key).takeIf { !it.isNaN() } else null

    /** `engineRpmProven` из vehicle.json; нет ключа (старый формат) — null, поведение как раньше. */
    private fun rpmProven(o: org.json.JSONObject): Boolean? =
        if (o.has("engineRpmProven")) o.optBoolean("engineRpmProven", false) else null

    /**
     * Значение, только если сигнал реально пришёл: VehicleGateway пишет -1 вместо пропуска,
     * а честный признак наличия — ключ в `raw`. Старый формат без `raw` — как есть.
     */
    private fun signal(o: org.json.JSONObject, key: String, rawId: String): Double? {
        val raw = o.optJSONObject("raw")
        if (raw != null && !raw.has(rawId)) return null
        return optNum(o, key)
    }

    /** Запас из vehicle.json (ключи пишутся только при наличии значения), с той же проверкой 0…2500. */
    private fun rangeOf(o: org.json.JSONObject): RangeSignals.Range = RangeSignals.Range(
        total = RangeSignals.km(optNum(o, "rangeTotal")),
        ev = RangeSignals.km(optNum(o, "rangeEv")),
        fuel = RangeSignals.km(optNum(o, "rangeFuel"))
    )

    private fun sendBye() {
        val m = guard ?: return
        runCatching { m.send(Message.obtain(null, ClusterGuardService.MSG_BYE)) }
    }

    private fun teardown() {
        if (ending) return
        ending = true
        handler.removeCallbacks(bindTimeout)
        handler.removeCallbacks(beat)
        handler.removeCallbacks(updater)
        vehicleSub?.close()
        vehicleSub = null
        sendBye()
        ClusterSafety.endClean(this, safetyBegan)
        runCatching { unbindService(guardConnection) }
        val connected = guard != null
        guard = null
        runCatching {
            views.forEach { wm?.removeViewImmediate(it) }
        }
        views.clear()
        cards.clear()
        wm = null
        ClusterSafety.endClean(this, safetyBegan)
        ClusterGuardService.stop(this, connected)
        // До killProcess: отпустить feed-lock и закрыть сессию EvoCar штатно.
        runCatching { VehicleGateway.stop() }
        stopSelf()
        // Смерть процесса гарантирует, что окон не осталось ни при каком сбое removeView.
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    private fun canOverlay(): Boolean = runCatching {
        val ops = getSystemService(AppOpsManager::class.java) ?: return false
        val uid = applicationInfo.uid
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, uid, packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, uid, packageName)
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    private fun watchDisplay() {
        // Один слушатель на сервис: повторный startLayer не должен регистрировать второй.
        if (displayListener != null) return
        val dm = getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                if (suspended) scheduleResume()
            }
            override fun onDisplayRemoved(displayId: Int) {
                if (!suspended && displayId == clusterDisplayId) suspendLayer()
            }
            override fun onDisplayChanged(displayId: Int) {
                if (suspended) {
                    // id мог смениться вместе с перезапуском HMI: годится любой подходящий.
                    if (displayId != Display.DEFAULT_DISPLAY) scheduleResume()
                    return
                }
                if (displayId != clusterDisplayId) return
                val d = dm.getDisplay(displayId) ?: return
                if (d.state != Display.STATE_ON) suspendLayer()
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, handler)
    }

    private var shutdownReceiver: android.content.BroadcastReceiver? = null

    /**
     * Штатное выключение ГУ (ACTION_SHUTDOWN): сессия безопасности закрывается чисто,
     * иначе выключение в первые [ClusterSafetyState.STABLE_MS] показа засчитывалось бы
     * «быстрым ребутом» и две короткие поездки блокировали бы слой. Аварийный ребут
     * (зависание, сброс по сторожу ядра) рассылки не даёт и по-прежнему считается.
     */
    private fun watchShutdown() {
        if (shutdownReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.action != Intent.ACTION_SHUTDOWN || ending) return
                Log.i(TAG, "shutdown: closing safety session")
                // Без удара после endClean: иначе сторож в onUnbind увидит «живой» heartbeat.
                handler.removeCallbacks(beat)
                handler.removeCallbacks(markStable)
                sendBye()
                ClusterSafety.endClean(this@ClusterOverlayService, safetyBegan)
                safetyBegan = false
                runCatching { VehicleGateway.stop() }
            }
        }
        shutdownReceiver = r
        runCatching {
            val f = android.content.IntentFilter(Intent.ACTION_SHUTDOWN)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED)
            else registerReceiver(r, f)
        }.onFailure {
            shutdownReceiver = null
            Log.w(TAG, "shutdown receiver: ${it.message}")
        }
    }

    private fun watchAppOps() {
        // Один watcher на сервис: без этого каждый повторный старт добавлял ещё один.
        if (appOpsWatcher != null) return
        val ops = getSystemService(AppOpsManager::class.java) ?: return
        val listener = AppOpsManager.OnOpChangedListener { op, pkg ->
            if (op == AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW &&
                (pkg == null || pkg == packageName) && !canOverlay()
            ) {
                handler.post { teardown() }
            }
        }
        appOpsWatcher = listener
        runCatching {
            ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, packageName, listener)
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "EvoDeck приборка", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
                .setContentTitle("EvoDeck на приборке")
                .setContentText("Виджеты профиля · сторож активен")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("EvoDeck на приборке")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .build()
        }
    }

    companion object {
        private const val TAG = "ClusterOverlay"
        private const val CHANNEL = "evodeck_cluster_overlay"
        private const val NOTIF_ID = 4182
        private const val SHOW_RETRY_MS = 60_000L
        private const val RESUME_DELAY_MS = 2_000L
        /** На загрузке ГУ сторож отвечал через 4,3 с (02.01.2027), прежних 3 с не хватило. */
        private const val BIND_TIMEOUT_MS = 15_000L
        /** Значение карточки: число (со знаком/дробью), необязательный пробел, единица. */
        /**
         * Можно ли показать окно виджета. С 1.82 размещение свободное: только экран
         * 1280×480 и непустой размер, зоны штатной приборки (карта/медиа/лампы) не
         * отсекают — иначе поставленный туда в редакторе виджет пропадал бы при запуске.
         * Строгие зоны B1 — только если они включены в [LayoutSpec.CLUSTER] (`enforceZones`).
         */
        fun isSafe(r: Zone): Boolean {
            val spec = LayoutSpec.CLUSTER
            if (r.width <= 0 || r.height <= 0) return false
            if (!Zone(0, 0, spec.width, spec.height).contains(r)) return false
            if (!spec.enforceZones) return true
            return spec.forbidden.none { it.inflated(spec.marginPx).intersects(r) }
        }

        /** Проверяет именно запущенный сервис, а не закэшированный процесс :cluster. */
        fun isRunning(ctx: Context): Boolean = runCatching {
            val am = ctx.getSystemService(ActivityManager::class.java) ?: return false
            @Suppress("DEPRECATION")
            am.getRunningServices(100).any {
                it.service.packageName == ctx.packageName &&
                    it.service.className == ClusterOverlayService::class.java.name
            }
        }.getOrDefault(false)

        fun start(
            ctx: Context,
            profileId: String? = null,
            layoutJson: String? = null,
            reload: Boolean = false,
            mediaOnly: Boolean = false,
            /** Пользователь сам нажал «Запустить»: снимает блокировку после падений. */
            manual: Boolean = false
        ) {
            runCatching {
                if (manual) ClusterSafety.enableManually(ctx)
                // Запоминаем намерение: после ребута слой поднимется сам.
                // «Только обложка» — не намерение включить весь слой (см. CoverLayerPolicy).
                if (!mediaOnly) setEnabled(ctx, true)
                freshPrefs(ctx).edit().putBoolean(PREF_MEDIA_ONLY, mediaOnly).commit()
                val i = Intent(ctx, ClusterOverlayService::class.java)
                profileId?.let { i.putExtra(EXTRA_PROFILE, it) }
                layoutJson?.let { i.putExtra(EXTRA_LAYOUT, it) }
                if (reload) i.putExtra(EXTRA_RELOAD, true)
                i.putExtra(EXTRA_MEDIA_ONLY, mediaOnly)
                // Тема — в Intent: кэш SharedPreferences процесса :cluster мог устареть.
                i.putExtra(EXTRA_SKIN, skinId(ctx))
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            }.onFailure { Log.w(TAG, "start failed: ${it.message}") }
        }

        /**
         * Применяет раскладку активного профиля к живому слою.
         * Не останавливает сервис: шлём reload, окна пересоздаются на месте.
         * Если слой не запущен — ничего не делает (автозапуска нет).
         * @return true, если слой был запущен и получил reload.
         */
        fun restartIfRunning(ctx: Context): Boolean {
            if (!isRunning(ctx)) return false
            val profile = ProfileStore.active(ctx)
            val json = ClusterLayoutStore.encode(ClusterLayoutStore(ctx, profile.id).load())
            start(ctx, profile.id, json, reload = true, mediaOnly = isMediaOnly(ctx))
            return true
        }

        /**
         * Не раньше этого uptime: даём системе подняться после ребута, но не ждём 3 минуты —
         * если слой был включён до перезагрузки, он возвращается почти сразу после старта
         * EvoDeck. Окно display 1 при необходимости переподнимает show() (до 60 с).
         */
        const val RESTORE_MIN_UPTIME_MS = 30_000L

        /** Превью приборки открыто в этом процессе (ставит [ClusterActivity]). */
        @Volatile
        var sessionOpen: Boolean = false

        /**
         * Возврат слоя из UI EvoDeck (не из BootReceiver — инвариант 3 CLUSTER-SAFETY):
         * пользователь включал слой, а после ребута/апдейта процесса :cluster нет и
         * обложка/виджеты пропали. Только если включён вручную и прошёл порог uptime.
         * После двух падений или двух ребутов ГУ подряд в первые минуты показа слой сам не
         * возвращается ([ClusterSafety.isBlocked]) — только кнопкой «Запустить приборку».
         */
        fun restoreFromUi(ctx: Context): Boolean {
            if (android.os.SystemClock.uptimeMillis() < RESTORE_MIN_UPTIME_MS) return false
            // Превью открыто в этом процессе: не поднимаем слой поверх его сессии,
            // иначе begin() слоя засчитает её как падение. Вернётся при следующем открытии EvoDeck.
            if (sessionOpen) {
                Log.i(TAG, "restore skipped: preview session is open")
                return false
            }
            // Зеркало тумблера обложки могло отстать (обновление со старой версии, API):
            // канон — features/f_cluster_cover основного процесса.
            // Обложка больше не требует слоя EvoDeck (штатная карточка через хук):
            // поднимаем слой только если он включён пользователем.
            if (!isEnabled(ctx)) return false
            if (ClusterSafety.isBlocked(ctx)) {
                Log.w(TAG, "restore skipped: layer is blocked")
                return false
            }
            val profile = ProfileStore.active(ctx)
            val json = ClusterLayoutStore.encode(ClusterLayoutStore(ctx, profile.id).load())
            start(ctx, profile.id, json, mediaOnly = false)
            return true
        }

        /** Зеркало тумблера `features/f_cluster_cover` для процесса `:cluster` (по умолчанию ВКЛ). */
        fun isCoverOn(ctx: Context): Boolean = freshPrefs(ctx).getBoolean(PREF_COVER, true)

        /** Слой поднят только ради обложки (весь слой пользователь не включал). */
        fun isMediaOnly(ctx: Context): Boolean = freshPrefs(ctx).getBoolean(PREF_MEDIA_ONLY, false)

        /**
         * Применяет тумблер обложки: пишет зеркало для `:cluster` и перестраивает живой слой
         * (весь слой — добавить/убрать MEDIA; «только обложка» при выключении снимается).
         * Если слоя нет и тумблер ВКЛ — поднимает «только обложку» по правилам [restoreFromUi].
         * @return что сделано, для журнала/тоста.
         */
        fun applyCover(ctx: Context, on: Boolean): String {
            val prev = isCoverOn(ctx)
            runCatching { freshPrefs(ctx).edit().putBoolean(PREF_COVER, on).commit() }
            return when {
                isRunning(ctx) -> if (prev == on) "слой уже показан" else {
                    restartIfRunning(ctx)
                    if (on) "обложка добавлена на приборку" else "обложка убрана с приборки"
                }
                on -> if (restoreFromUi(ctx)) "обложка на приборке включена" else "включится, когда загрузится система"
                else -> "обложка выключена"
            }
        }

        fun stop(ctx: Context) {
            runCatching {
                freshPrefs(ctx).edit()
                    .putBoolean(PREF_ENABLED, false).apply()
            }
            ctx.stopService(Intent(ctx, ClusterOverlayService::class.java))
        }

        /** Пользователь включал слой на приборке: после ребута его надо поднять снова. */
        fun isEnabled(ctx: Context): Boolean = freshPrefs(ctx)
            .getBoolean(PREF_ENABLED, false)

        /**
         * Фон приборки EvoDeck: по умолчанию **выключен** — полноэкранный фон закрывал
         * карту навигатора и медиа (Android-окна дисплея приборки). Ключ `backdrop_v2`:
         * прежний `backdrop` (в 1.80 по умолчанию true) не читаем, чтобы после обновления
         * карта вернулась; включить снова — кнопка «Фон» в редакторе.
         */
        fun isBackdropEnabled(ctx: Context): Boolean = freshPrefs(ctx)
            .getBoolean(PREF_BACKDROP, false)

        /** Масштаб виджетов EvoDeck (0.5..1.2); по умолчанию меньше 100%. */
        fun scale(ctx: Context): Float = ClusterScale.normalize(
            freshPrefs(ctx).getFloat(PREF_SCALE, ClusterScale.DEFAULT)
        )

        fun setScale(ctx: Context, value: Float): Boolean {
            runCatching {
                freshPrefs(ctx).edit()
                    .putFloat(PREF_SCALE, ClusterScale.normalize(value)).apply()
            }
            return if (isRunning(ctx)) restartIfRunning(ctx) else false
        }

        /** id темы слоя приборки ([ClusterSkin]); по умолчанию — «Космос». */
        fun skinId(ctx: Context): String = ClusterSkin.normalizeId(
            runCatching { freshPrefs(ctx).getString(PREF_SKIN, null) }.getOrNull()
        )

        fun currentSkin(ctx: Context): ClusterSkin = ClusterSkin.byId(skinId(ctx))

        /**
         * Сохраняет тему и применяет её к живому слою (reload окон на месте).
         * @return true, если слой был запущен и получил reload.
         */
        fun setSkin(ctx: Context, id: String): Boolean {
            val norm = ClusterSkin.normalizeId(id)
            runCatching {
                freshPrefs(ctx).edit()
                    .putString(PREF_SKIN, norm).commit()
            }
            return restartIfRunning(ctx)
        }

        /**
         * Prefs, перечитанные с диска при изменении файла: слой живёт в `:cluster`,
         * а выбор делается в основном процессе.
         */
        @Suppress("DEPRECATION")
        private fun freshPrefs(ctx: Context) =
            ctx.getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS)

        /** Переключает фон и перезапускает живой слой, если он запущен. */
        fun setBackdropEnabled(ctx: Context, on: Boolean): Boolean {
            runCatching {
                freshPrefs(ctx).edit()
                    .putBoolean(PREF_BACKDROP, on).apply()
            }
            return if (isRunning(ctx)) restartIfRunning(ctx) else false
        }

        private fun setEnabled(ctx: Context, on: Boolean) {
            runCatching {
                freshPrefs(ctx).edit()
                    .putBoolean(PREF_ENABLED, on).apply()
            }
        }

        private const val PREFS = "cluster_overlay"
        private const val PREF_ENABLED = "enabled"
        private const val PREF_BACKDROP = "backdrop_v2"
        private const val PREF_SCALE = "scale"
        private const val PREF_SKIN = "skin"
        private const val PREF_COVER = "cover"
        private const val PREF_MEDIA_ONLY = "media_only"
        private const val EXTRA_MEDIA_ONLY = "media_only"
        private const val EXTRA_SKIN = "skin"
        private const val EXTRA_CLUSTER_MAP = "cluster_map"
        private const val EXTRA_PROFILE = "profile"
        private const val EXTRA_LAYOUT = "layout"
        private const val EXTRA_RELOAD = "reload"
    }
}
