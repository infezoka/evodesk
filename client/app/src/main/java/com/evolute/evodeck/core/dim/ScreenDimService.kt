package com.evolute.evodeck.core.dim

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.ui.home.HomeActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground-сервис «Затемнение экрана»: держит одно полноэкранное чёрное окно
 * `TYPE_APPLICATION_OVERLAY` с непрозрачностью из [ScreenDim].
 *
 * Окно не принимает фокус и касания (`FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`):
 * все нажатия проходят к приложениям под ним. Непрозрачность задаётся
 * `LayoutParams.alpha` (а не цветом фона): Android 12+ при пропуске касаний
 * сквозь чужой overlay проверяет именно альфу окна.
 *
 * Обновление на лету: из главного потока того же процесса — прямой вызов
 * ([show]), иначе intent с [EXTRA_PERCENT]. Каждая команда несёт монотонный
 * номер [EXTRA_SEQ]: intent, пришедший позже более новой команды, игнорируется
 * ([ScreenDim.isStaleSeq]). 0 % или [ACTION_STOP] — окно снимается, сервис
 * останавливается. Остановка снаружи идёт тоже intent'ом, а не `stopService`:
 * остановка до `startForeground` после `startForegroundService` роняет процесс
 * («did not then call Service.startForeground»).
 *
 * Задний ход: пока включена R, окно снято (камера заднего вида не затемняется),
 * после выхода из R возвращается. Источники — [VehicleGateway.state] (если поток
 * ведёт этот процесс) и `files/vehicle.json` (если поток в `:cluster`); сервис
 * поток данных НЕ запускает. Нет свежих данных — окно как обычно.
 */
class ScreenDimService : Service() {

    private var wm: WindowManager? = null
    private var view: View? = null
    private var lp: WindowManager.LayoutParams? = null
    /** Кнопка поверх слоя ([syncExit]): выход без ПК/ADB. */
    private var exitView: TextView? = null
    private var exitPercent = 0
    private var exitHint = false
    private var exitJob: Job? = null
    /** Кэш оконного контекста (API 30+): один на сервис, сбрасывается при ошибке окна. */
    private var winCtx: Context? = null
    /** Непрозрачность показанного окна; 0 — окна нет. */
    private var shownPercent = 0
    /** Желаемый процент (без учёта R); 0 — сервис должен остановиться. */
    private var targetPercent = 0
    /** Окно снято из-за заднего хода. */
    private var reverseHidden = false
    /** Ключ показанного уведомления ([notifKey]); -1 — текст неизвестен/минимальный. */
    private var notifiedKey = -1
    private var lastStartId = 0

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var gearJob: Job? = null
    /** Последний разбор vehicle.json (читается в IO, используется в main). */
    @Volatile private var fileGear: FileGear? = null

    private class FileGear(val mtime: Long, val selector: Int?, val reverse: Int?)

    override fun onCreate() {
        super.onCreate()
        // startForeground — первым делом: иначе startForegroundService() уронит процесс,
        // даже если сервис сразу остановится (нет доступа, 0 %). Текст — запрошенный
        // процент (превью слайдера ещё не сохранено в prefs), иначе сохранённый.
        val requested = requestedPercent
        goForeground(if (ScreenDim.isActive(requested)) requested else ScreenDim.scheduledNow(this))
        live = WeakReference(this)
        pendingStart = false
        watchGear()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        synchronized(ScreenDim.gate) { handle(intent, startId) }

    private fun handle(intent: Intent?, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_STOP) {
            // Кнопка «Выключить» в уведомлении: запоминаем 0, чтобы не поднять при загрузке;
            // ещё не доставленные старые команды после этого игнорируются.
            Journal.line("ScreenDim: выключено из уведомления")
            lastAppliedSeq = seqGen.incrementAndGet()
            requestedPercent = 0
            ScreenDim.save(this, 0)
            shutdown(startId)
            return START_NOT_STICKY
        }
        // intent == null — перезапуск системой после убийства процесса (START_STICKY):
        // берём то, что положено сейчас по расписанию, без номера.
        val hasPercent = intent != null && intent.hasExtra(EXTRA_PERCENT)
        val seq = if (hasPercent) intent!!.getLongExtra(EXTRA_SEQ, 0L) else 0L
        // Старт дошёл в живой экземпляр, onCreate не будет.
        val newest = seq == 0L || seq >= seqGen.get()
        if (newest) pendingStart = false
        if (ScreenDim.isStaleSeq(seq, lastAppliedSeq)) {
            // Пришла не по порядку: уже применено более новое значение — его и держим.
            return if (ScreenDim.isActive(targetPercent)) {
                live = WeakReference(this)
                START_STICKY
            } else {
                // Показанное уже опубликовала более новая команда.
                shutdown(startId, publish = false)
                START_NOT_STICKY
            }
        }
        if (seq > 0L) lastAppliedSeq = seq
        val percent = ScreenDim.clamp(
            if (hasPercent) intent!!.getIntExtra(EXTRA_PERCENT, 0) else ScreenDim.scheduledNow(this)
        )
        if (!ScreenDim.isActive(percent) || !ScreenDim.canOverlay(this)) {
            if (newest && ScreenDim.isActive(percent)) ScreenDim.failed(this)
            shutdown(startId, publish = newest)
            return START_NOT_STICKY
        }
        val notify = intent?.getBooleanExtra(EXTRA_NOTIFY, true) ?: true
        if (!applyPercent(percent, notify)) {
            if (newest) ScreenDim.failed(this)
            shutdown(startId, publish = newest)
            return START_NOT_STICKY
        }
        if (newest) ScreenDim.confirmed()
        // Мог быть вызван shutdown() напрямую, а затем пришёл новый старт: снова «живой».
        live = WeakReference(this)
        return START_STICKY
    }

    /** Прямой вызов из главного потока: номер [seq] самый свежий по построению. */
    private fun applyDirect(percent: Int, notify: Boolean, seq: Long): Boolean {
        lastAppliedSeq = seq
        return applyPercent(percent, notify)
    }

    /** Показать/обновить окно. Только главный поток. false — окно не добавилось. */
    private fun applyPercent(percent: Int, notify: Boolean): Boolean {
        val p = ScreenDim.clamp(percent)
        if (!ScreenDim.isActive(p)) {
            shutdown(lastStartId)
            return true
        }
        targetPercent = p
        val ok = syncWindow()
        // Превью слайдера (notify=false) не трогает уведомление, но если там ещё «выкл»
        // или минимальный текст — обновляем сразу, чтобы оно не залипало.
        if (ok) ScreenDim.publish(p)
        if (ok && (notify || !ScreenDim.isActive(notifiedKey / 2))) updateNotification()
        return ok
    }

    /**
     * Приводит окно к [ScreenDim.windowPercent]: на R — снято, иначе показано.
     * Ошибка WindowManager (окно сняли снаружи, умер токен) — сброс ссылок и одна
     * повторная попытка с новым оконным контекстом.
     */
    private fun syncWindow(): Boolean {
        val want = ScreenDim.windowPercent(targetPercent, reverseHidden)
        if (!ScreenDim.isActive(want)) {
            detach()
            return true
        }
        return runCatching { showWindow(want) }
            .recoverCatching { first ->
                Journal.err("ScreenDim overlay, повтор", first)
                detach()
                winCtx = null
                attach(want)
            }
            .onFailure {
                Journal.err("ScreenDim overlay", it)
                detach()
            }
            .isSuccess
    }

    private fun showWindow(percent: Int) {
        val v = view
        val params = lp
        val manager = wm
        if (v != null && params != null && manager != null) {
            if (percent != shownPercent) {
                // Кнопка — до потемнения: не добавилась — слой темнее не станет.
                syncExit(manager, windowContext(), percent)
                params.alpha = ScreenDim.alphaOf(percent)
                manager.updateViewLayout(v, params)
                shownPercent = percent
                BarDim.apply(this, percent)
            }
        } else {
            attach(percent)
        }
    }

    private fun attach(percent: Int) {
        val ctx = windowContext()
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = View(ctx).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            alpha = ScreenDim.alphaOf(percent)
            title = "EvoDeck/dim"
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // Не отступать от системных панелей: затемняем весь доступный экран.
                setFitInsetsTypes(0)
            }
        }
        manager.addView(v, params)
        try {
            syncExit(manager, ctx, percent)
        } catch (t: Throwable) {
            // Без кнопки выхода затемнение не показываем: иначе экран не вернуть без ПК.
            runCatching { manager.removeViewImmediate(v) }
            throw t
        }
        wm = manager
        view = v
        lp = params
        shownPercent = percent
        BarDim.apply(this, percent)
        Journal.line("ScreenDim: окно показано ($percent%)")
    }

    /**
     * Кнопка выхода под показанный [percent]: появляется с [ScreenDim.EXIT_MIN_PERCENT], ниже — снимается. Это отдельное
     * touchable-окно поверх слоя; один тап ставит 0. Бросает, если окно не добавилось: без выхода темноту не показываем.
     */
    private fun syncExit(manager: WindowManager, ctx: Context, percent: Int) {
        if (!ScreenDim.exitVisible(percent)) {
            removeExit(manager)
            return
        }
        val shown = exitView
        if (shown == null) {
            addExitButton(manager, ctx, percent)
        } else if (percent != exitPercent) {
            shown.text = ScreenDim.exitLabel(percent, exitHint)
        }
        exitPercent = percent
    }

    private fun removeExit(manager: WindowManager?) {
        exitJob?.cancel()
        exitJob = null
        val v = exitView ?: return
        exitView = null
        exitPercent = 0
        runCatching { manager?.removeViewImmediate(v) }
            .onFailure { Journal.err("ScreenDim removeView exit", it) }
    }

    /** Первые [ScreenDim.EXIT_HINT_MS] — текст «нажмите, чтобы выключить», дальше — небольшой полупрозрачный значок. */
    private fun addExitButton(manager: WindowManager, ctx: Context, percent: Int) {
        val density = ctx.resources.displayMetrics.density
        val height = (40 * density).toInt()
        val pill = TextView(ctx).apply {
            text = ScreenDim.exitLabel(percent, hint = true)
            contentDescription = "Выключить затемнение"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
            minHeight = height
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = height / 2f
                setColor(Color.argb(215, 28, 28, 28))
                setStroke(
                    (1 * density).toInt().coerceAtLeast(1),
                    Color.argb(130, 255, 255, 255)
                )
            }
            isClickable = true
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            // Второй тап до снятия окна не должен выключить то, что успели включить после первого.
            var used = false
            setOnClickListener { btn ->
                if (used) return@setOnClickListener
                used = true
                Journal.line("ScreenDim: выключено кнопкой на слое")
                btn.post { ScreenDim.off(this@ScreenDimService) }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = (12 * density).toInt()
            title = "EvoDeck/dim-off"
            windowAnimations = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        manager.addView(pill, params)
        exitView = pill
        exitHint = true
        exitJob?.cancel()
        exitJob = scope.launch {
            delay(ScreenDim.EXIT_HINT_MS)
            if (exitView !== pill) return@launch
            exitHint = false
            pill.text = ScreenDim.exitLabel(exitPercent, hint = false)
            pill.alpha = EXIT_IDLE_ALPHA
        }
    }

    /**
     * На API 30+ — оконный контекст основного дисплея (кэшируется: каждый
     * createWindowContext регистрирует новый токен); иначе сам сервис.
     */
    private fun windowContext(): Context {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return this
        winCtx?.let { return it }
        val created = runCatching {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display: Display? = dm.getDisplay(Display.DEFAULT_DISPLAY)
            if (display == null) {
                null
            } else {
                createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
            }
        }.onFailure { Journal.err("ScreenDim windowContext", it) }.getOrNull()
        winCtx = created
        return created ?: this
    }

    private fun detach() {
        val v = view
        val manager = wm
        val had = shownPercent > 0 || v != null || exitView != null
        removeExit(manager)
        view = null
        lp = null
        wm = null
        shownPercent = 0
        if (had) BarDim.apply(this, 0)
        if (v != null && manager != null) {
            runCatching { manager.removeViewImmediate(v) }
                .onFailure { Journal.err("ScreenDim removeView", it) }
            Journal.line("ScreenDim: окно убрано")
        }
    }

    /**
     * Снять окно и остановиться: `stopSelfResult(startId)` — если за это время
     * пришёл более новый старт (слайдер снова > 0), сервис не останавливается,
     * и следующий onStartCommand снова покажет окно.
     */
    private fun shutdown(startId: Int, publish: Boolean = true) {
        targetPercent = 0
        detach()
        // Плитки и диалоги узнают сразу, кто бы ни выключил: кнопка, уведомление, ошибка окна.
        if (publish) ScreenDim.publish(0)
        // Сразу «не живой»: следующий show() пойдёт через intent, а не в умирающий экземпляр.
        if (live?.get() === this) live = null
        runCatching { stopSelfResult(startId) }
    }

    override fun onDestroy() {
        gearJob = null
        scope.cancel()
        detach()
        winCtx = null
        if (live?.get() === this) {
            live = null
            ScreenDim.publish(0)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ------------------------------------------------------------ задний ход

    /**
     * Следит за R: подписка на [VehicleGateway.state] (мгновенно, если поток в этом
     * процессе) и лёгкий опрос `vehicle.json` раз в [ScreenDim.REVERSE_POLL_MS]
     * (stat, разбор только при смене mtime) — если поток ведёт `:cluster`.
     * Поток данных не запускается. Любая ошибка — «нет данных», окно как обычно.
     */
    private fun watchGear() {
        if (gearJob != null) return
        gearJob = scope.launch {
            launch {
                runCatching { VehicleGateway.state.collect { onGearTick() } }
                    .onFailure { if (it !is CancellationException) Journal.err("ScreenDim gear state", it) }
            }
            val file = File(filesDir, "vehicle.json")
            while (isActive) {
                fileGear = withContext(Dispatchers.IO) { readFileGear(file, fileGear) }
                onGearTick()
                delay(ScreenDim.REVERSE_POLL_MS)
            }
        }
    }

    private fun readFileGear(file: File, prev: FileGear?): FileGear? = runCatching {
        val mtime = file.lastModified()
        when {
            mtime <= 0L -> null
            prev != null && prev.mtime == mtime -> prev
            else -> {
                val (sel, rev) = ScreenDim.gearFromSnapshot(file.readText())
                FileGear(mtime, sel, rev)
            }
        }
    }.getOrNull()

    private fun currentReverse(): Boolean = runCatching {
        val s = VehicleGateway.state.value
        val proc = s.receivedAtMs?.let {
            ScreenDim.GearSample(s.gearSelector, s.reverse, SystemClock.elapsedRealtime() - it)
        }
        val fg = fileGear
        val file = fg?.let {
            ScreenDim.GearSample(it.selector, it.reverse, System.currentTimeMillis() - it.mtime)
        }
        ScreenDim.reverseActive(proc, file)
    }.getOrDefault(false)

    /** Главный поток. Окно трогаем только при смене R. */
    private fun onGearTick() {
        val r = currentReverse()
        if (r == reverseHidden) return
        reverseHidden = r
        Journal.line(if (r) "ScreenDim: R — окно снято" else "ScreenDim: выход из R — окно возвращено")
        if (!ScreenDim.isActive(targetPercent)) return
        if (!syncWindow()) {
            // Окно после R не вернулось: не держим «N%» в плитке и уведомлении без слоя.
            shutdown(lastStartId)
            return
        }
        updateNotification()
    }

    // ------------------------------------------------------------ уведомление

    private fun notifKey(percent: Int, hidden: Boolean): Int =
        ScreenDim.clamp(percent) * 2 + (if (hidden) 1 else 0)

    /** Уведомление с текущим процентом и признаком R, если текст изменился. */
    private fun updateNotification() {
        val key = notifKey(targetPercent, reverseHidden)
        if (key == notifiedKey) return
        runCatching {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, notification(targetPercent, reverseHidden))
            notifiedKey = key
        }.onFailure { Journal.err("ScreenDim notify", it) }
    }

    /** startForeground с полным уведомлением, при ошибке — с минимальным. */
    private fun goForeground(percent: Int) {
        val full = runCatching {
            startForeground(NOTIF_ID, notification(percent, false))
            notifiedKey = notifKey(percent, false)
        }.onFailure { Journal.err("ScreenDim startForeground", it) }.isSuccess
        if (full) return
        notifiedKey = -1
        runCatching { startForeground(NOTIF_ID, minimalNotification()) }
            .onFailure { Journal.err("ScreenDim startForeground (минимальное)", it) }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            nm.getNotificationChannel(CHANNEL) == null
        ) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    "EvoDeck: затемнение экрана",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Чёрный полупрозрачный слой поверх экрана"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun builder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

    /** Без PendingIntent'ов и действий: только чтобы не уронить процесс. */
    private fun minimalNotification(): Notification {
        runCatching { ensureChannel(getSystemService(NOTIFICATION_SERVICE) as NotificationManager) }
        return builder()
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("EvoDeck: затемнение экрана")
            .setOngoing(true)
            .build()
    }

    private fun notification(percent: Int, hidden: Boolean): Notification {
        ensureChannel(getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenDimService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val offAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Выключить",
            stop
        ).build()
        val text = "Затемнение ${ScreenDim.label(percent)}" +
            if (hidden && ScreenDim.isActive(percent)) " · снято на R" else ""
        return builder()
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("EvoDeck: затемнение экрана")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(offAction)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "screen_dim"
        private const val NOTIF_ID = 4210
        private const val EXIT_IDLE_ALPHA = 0.45f

        const val ACTION_UPDATE = "com.evolute.evodeck.dim.UPDATE"
        const val ACTION_STOP = "com.evolute.evodeck.dim.STOP"
        const val EXTRA_PERCENT = "percent"
        const val EXTRA_NOTIFY = "notify"
        /** Монотонный номер команды ([ScreenDim.isStaleSeq]). */
        const val EXTRA_SEQ = "seq"

        /** Живой экземпляр в этом процессе (слабая ссылка: не держит сервис). */
        @Volatile
        private var live: WeakReference<ScreenDimService>? = null

        /** startForegroundService() уже вызван, onCreate ещё не пришёл. */
        @Volatile
        private var pendingStart = false

        /** Номера команд show/stop в этом процессе. */
        private val seqGen = AtomicLong(0L)

        /** Номер последней применённой команды (сервис может пересоздаваться). */
        @Volatile
        private var lastAppliedSeq = 0L

        /** Последний запрошенный процент (для текста уведомления в onCreate). */
        @Volatile
        private var requestedPercent = 0

        /** Сервис запущен (или запускается) в этом процессе. */
        val isRunning: Boolean get() = live?.get() != null || pendingStart

        /** Последняя команда ещё в пути: результат сервис сообщит сам. */
        internal val awaiting: Boolean get() = lastAppliedSeq < seqGen.get()

        /**
         * Показать/обновить окно с [percent] > 0. Вызывающий уже проверил доступ
         * ([ScreenDim.apply]). Никогда не бросает; false — запуск не удался.
         */
        internal fun show(ctx: Context, percent: Int, notify: Boolean): Boolean {
            val p = ScreenDim.clamp(percent)
            val seq = seqGen.incrementAndGet()
            requestedPercent = p
            val svc = live?.get()
            if (svc != null && Looper.myLooper() == Looper.getMainLooper()) {
                // Слайдер в том же процессе: без intent'ов на каждый шаг.
                return runCatching { svc.applyDirect(p, notify, seq) }
                    .onFailure { Journal.err("ScreenDim show", it) }
                    .getOrDefault(false)
            }
            return send(ctx, p, notify, seq, foreground = svc == null)
        }

        /** Убрать окно и остановить сервис. Никогда не бросает. */
        fun stop(ctx: Context) {
            val seq = seqGen.incrementAndGet()
            requestedPercent = 0
            val svc = live?.get()
            if (svc != null && Looper.myLooper() == Looper.getMainLooper()) {
                lastAppliedSeq = seq
                runCatching { svc.shutdown(svc.lastStartId) }
                    .onFailure { Journal.err("ScreenDim stop", it) }
                return
            }
            // Живого экземпляра нет: старты, которые ещё в пути, должны прийти уже устаревшими.
            if (svc == null) lastAppliedSeq = seq
            // Ничего не запущено и не запускается — останавливать нечего.
            if (svc == null && !pendingStart) return
            // Не stopService: см. KDoc класса. Старт с 0 % сервис сам снимет окно и остановится.
            send(ctx, 0, notify = false, seq = seq, foreground = false)
        }

        private fun send(
            ctx: Context,
            percent: Int,
            notify: Boolean,
            seq: Long,
            foreground: Boolean
        ): Boolean {
            val app = ctx.applicationContext
            val i = Intent(app, ScreenDimService::class.java)
                .setAction(ACTION_UPDATE)
                .putExtra(EXTRA_PERCENT, percent)
                .putExtra(EXTRA_NOTIFY, notify)
                .putExtra(EXTRA_SEQ, seq)
            return runCatching {
                if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    pendingStart = true
                    app.startForegroundService(i)
                } else {
                    // Сервис уже foreground (или запускается как foreground) — startService разрешён.
                    app.startService(i)
                }
                true
            }.onFailure {
                if (foreground) pendingStart = false
                Journal.err("ScreenDim start", it)
            }.getOrDefault(false)
        }
    }
}
