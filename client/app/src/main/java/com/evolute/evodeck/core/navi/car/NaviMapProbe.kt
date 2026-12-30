package com.evolute.evodeck.core.navi.car

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import androidx.car.app.ICarApp
import androidx.car.app.SessionInfo
import androidx.car.app.SessionInfoIntentEncoder
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.navi.NaviVoiceControl
import java.io.File
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * «Проверить карту для приборки»: отдаст ли Навигатор карту и манёвры самому EvoDeck (docs/CLUSTER-MINIMAP.md).
 *
 * Только по кнопке и на стоящей машине. На приборку ничего не выводит: карта рисуется в буфер в памяти, последний кадр виден в
 * диагностике и на диск не пишется — на нём видно, где стоит машина.
 */
@SuppressLint("RestrictedApi")
object NaviMapProbe {
    /** Итог последней проверки, идёт в пакет логов. */
    const val FILE = "navi-map.txt"

    data class State(val running: Boolean = false, val line: String? = null, val report: NaviMapReport? = null, val frame: Bitmap? = null, val error: String? = null)

    /** Окно под карту из макета сцены. */
    private const val W = 580
    private const val H = 400
    private const val DPI = 160
    private const val BIND_MS = 10_000L
    private const val SURFACE_MS = 10_000L
    private const val WATCH_MS = 20_000L
    private const val FRAME_EVERY_MS = 1_000L
    private const val ACTION = "androidx.car.app.CarAppService"
    private const val FEATURE_CLUSTER = "androidx.car.app.category.FEATURE_CLUSTER"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private var job: Job? = null

    @Synchronized
    fun start(ctx: Context) {
        if (job?.isActive == true) return
        NaviMapReport.busyReason(VehicleGateway.state.value.speedKmh)?.let {
            _state.value = State(error = it)
            return
        }
        val app = ctx.applicationContext
        _state.value = State(running = true, line = "Ищу Навигатор…")
        job = scope.launch {
            try {
                val r = run(app)
                _state.value = State(report = r.first, frame = r.second)
                val at = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())
                runCatching { File(app.filesDir, FILE).writeText(r.first.file(at, BuildConfig.VERSION_NAME)) }
                Journal.line("карта для приборки: ${r.first.verdict}")
            } catch (e: CancellationException) {
                _state.value = State()
                throw e
            } catch (e: Throwable) {
                _state.value = State(error = "Проверка не прошла: ${e.javaClass.simpleName}")
                Journal.line("карта для приборки: сбой $e")
            }
        }
    }

    @Synchronized
    fun cancel() {
        job?.cancel()
        job = null
    }

    private fun say(line: String) {
        _state.value = _state.value.copy(line = line)
    }

    private suspend fun run(app: Context): Pair<NaviMapReport, Bitmap?> {
        val began = SystemClock.elapsedRealtime()
        val steps = Collections.synchronizedList(ArrayList<String>())
        val log = { s: String -> steps += String.format(Locale.ROOT, "%5.1f с  %s", (SystemClock.elapsedRealtime() - began) / 1000.0, s) }
        val pm = app.packageManager
        val version = runCatching { pm.getPackageInfo(NaviVoiceControl.PKG, 0).versionName }.getOrNull() ?: return NaviMapReport() to null
        val found = runCatching {
            pm.queryIntentServices(Intent(ACTION).setPackage(NaviVoiceControl.PKG), PackageManager.GET_RESOLVED_FILTER)
        }.getOrDefault(emptyList()).firstOrNull()
        val info = found?.serviceInfo ?: return NaviMapReport(navigator = version) to null
        var report = NaviMapReport(
            navigator = version, service = info.name.substringAfterLast('.'),
            cluster = found.filter?.hasCategory(FEATURE_CLUSTER) == true, width = W, height = H
        )
        val component = ComponentName(info.packageName, info.name)
        val intent = Intent(ACTION).setComponent(component)
        // Своя сессия: у ускорителя карт она другая, его окно не отбираем.
        SessionInfoIntentEncoder.encode(SessionInfo(SessionInfo.DISPLAY_TYPE_CLUSTER, "evodeck-probe"), intent)

        val binder = CompletableDeferred<IBinder?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) { binder.complete(service) }
            override fun onServiceDisconnected(name: ComponentName?) { log("Навигатор закрыл связь") }
            override fun onNullBinding(name: ComponentName?) { binder.complete(null) }
        }
        val frames = Frames()
        var session: NaviMapSession? = null
        say("Связываюсь с Навигатором…")
        try {
            val bound = runCatching { app.bindService(intent, connection, Context.BIND_AUTO_CREATE) }
            if (bound.getOrNull() != true) {
                throw NaviMapSession.Stop("связь", NaviMapReport.reason(bound.exceptionOrNull()?.toString()), bound.exceptionOrNull() is SecurityException)
            }
            val b = withTimeoutOrNull(BIND_MS) { binder.await() } ?: throw NaviMapSession.Stop("связь", "служба не ответила", false)
            log("связь есть")
            val s = NaviMapSession(ICarApp.Stub.asInterface(b), app.packageName, log).also { session = it }
            report = report.copy(api = s.hello())
            say("Навигатор признал EvoDeck, прошу карту…")
            val config = Configuration(app.resources.configuration).apply {
                screenWidthDp = W
                screenHeightDp = H
                densityDpi = DPI
                uiMode = uiMode and Configuration.UI_MODE_NIGHT_MASK.inv() or Configuration.UI_MODE_NIGHT_YES
            }
            s.open(Intent(Intent.ACTION_MAIN).setComponent(component), config)
            if (s.give(frames.reader.surface, W, H, DPI, SURFACE_MS)) {
                report = report.copy(surfaceAsked = true)
                val until = SystemClock.elapsedRealtime() + WATCH_MS
                while (SystemClock.elapsedRealtime() < until) {
                    say("Смотрю, что рисует Навигатор: кадров ${frames.count.get()}, осталось ${(until - SystemClock.elapsedRealtime()) / 1000} с")
                    delay(500)
                }
            }
        } catch (e: NaviMapSession.Stop) {
            log("${e.step}: отказ, ${e.reason}")
            report = report.copy(refusal = NaviMapReport.Refusal(e.step, e.reason, e.unknownHost))
        } finally {
            withContext(NonCancellable) {
                session?.close(frames.reader.surface, W, H, DPI)
                runCatching { app.unbindService(connection) }
                frames.close()
            }
        }
        log("закрыто")
        return report.copy(
            frames = frames.count.get(), picture = NaviMapReport.isPicture(frames.colors),
            template = session?.template, trip = session?.trip?.takeUnless { it.isEmpty },
            asked = session?.asked?.let { synchronized(it) { it.toSet() } }.orEmpty(), steps = synchronized(steps) { steps.toList() }
        ) to frames.last
    }

    /** Буфер вместо экрана: считает кадры, раз в секунду копирует один. */
    private class Frames {
        val count = AtomicInteger()
        @Volatile var last: Bitmap? = null
            private set
        @Volatile var colors = 0
            private set
        private val thread = HandlerThread("evodeck-navi-map").apply { start() }
        private var copiedAt = 0L
        val reader: ImageReader = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 3).apply {
            setOnImageAvailableListener({ r ->
                runCatching { r.acquireLatestImage() }.getOrNull()?.use { img ->
                    count.incrementAndGet()
                    val now = SystemClock.elapsedRealtime()
                    if (last == null || now - copiedAt >= FRAME_EVERY_MS) {
                        copiedAt = now
                        runCatching { copy(img) }
                    }
                }
            }, Handler(thread.looper))
        }

        private fun copy(img: Image) {
            val p = img.planes[0]
            val wide = Bitmap.createBitmap(p.rowStride / p.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            wide.copyPixelsFromBuffer(p.buffer)
            val b = if (wide.width == img.width) wide else Bitmap.createBitmap(wide, 0, 0, img.width, img.height)
            val seen = HashSet<Int>()
            for (y in 0 until b.height step 16) for (x in 0 until b.width step 16) seen += b.getPixel(x, y)
            colors = seen.size
            last = b
        }

        fun close() {
            reader.close()
            thread.quitSafely()
        }
    }
}
