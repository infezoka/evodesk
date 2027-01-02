package com.evolute.evodeck.ui.cluster

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.brakelight.BrakeLightRuntime
import com.evolute.evodeck.core.fogbrake.FogBrakeRuntime
import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.ui.collectAsStateWhenStarted
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoTheme
import kotlinx.coroutines.delay
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Предпросмотр приборки EvoDeck на дисплее 1 (1280x480).
 *
 * Окно прозрачное: штатная приборка видна под слоем EvoDeck. Критичные элементы
 * (спидометр внизу по центру, лампы, передача) не перекрываются — в превью их нет.
 */
class ClusterActivity : ComponentActivity() {

    private var startedAt = 0L
    private var began = false
    private var vehicleHeld = false
    private var sessionOpen = false
    private var previewArg = false
    private var contentShown = false
    private var guard: Messenger? = null
    private var guardBinder: IBinder? = null
    private var guardDeath: IBinder.DeathRecipient? = null
    private var guardBound = false
    private var guardStarted = false
    private val handler = Handler(Looper.getMainLooper())
    private val beat = object : Runnable {
        override fun run() {
            val m = guard ?: return
            runCatching {
                m.send(Message.obtain(null, ClusterGuardService.MSG_BEAT, Process.myPid(), 0))
            }.onFailure { finish() }
            handler.postDelayed(this, 500L)
        }
    }
    private val bindTimeout = Runnable { if (guard == null) finish() }
    private val guardConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (isFinishing || isDestroyed) return
            if (service == null) { finish(); return }
            handler.removeCallbacks(bindTimeout)
            val m = Messenger(service)
            guard = m
            guardBinder = service
            val death = IBinder.DeathRecipient { handler.post { if (guard === m) finish() } }
            guardDeath = death
            runCatching { service.linkToDeath(death, 0) }.onFailure { finish(); return }
            if (!vehicleHeld) {
                VehicleGateway.start(this@ClusterActivity, owner = VEHICLE_OWNER)
                vehicleHeld = true
            }
            if (!contentShown) {
                contentShown = true
                showPreview(previewArg)
            }
            handler.removeCallbacks(beat)
            handler.post(beat)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            guard = null
            if (!isFinishing && !isDestroyed) finish()
        }

        override fun onBindingDied(name: ComponentName?) {
            guard = null
            if (!isFinishing && !isDestroyed) finish()
        }

        override fun onNullBinding(name: ComponentName?) {
            if (!isFinishing && !isDestroyed) finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startedAt = System.currentTimeMillis()
        val preview = intent.getBooleanExtra(EXTRA_PREVIEW, false)

        // После смерти процесса систему не воскрешаем: слой не должен возвращаться сам.
        if (savedInstanceState != null) {
            finish()
            return
        }
        if (!preview && !ClusterSafety.isEnabled(this)) {
            finish()
            return
        }
        // Слой overlay уже показан: у него своя сессия безопасности и цель сторожа (:cluster).
        // begin()/setTarget превью перезаписали бы общее состояние, и сторож убивал бы не тот
        // процесс — превью не открываем и файлы не трогаем.
        if (ClusterOverlayService.isRunning(this)) {
            android.widget.Toast.makeText(
                this, "Слой приборки уже запущен: превью недоступно", android.widget.Toast.LENGTH_SHORT
            ).show()
            finish()
            return
        }
        // Ставим сразу синхронно: до привязки к сторожу restoreFromUi не должен успеть
        // поднять слой поверх ещё не начатой сессии превью.
        ClusterOverlayService.sessionOpen = true
        sessionOpen = true
        previewArg = preview
        ClusterSafety.setTarget(this, packageName)
        // Сессия открывается до запуска сторожа: иначе при зависании до первого
        // MSG_BEAT сторож не отличит превью от старой незакрытой сессии.
        if (!ClusterSafety.begin(this)) { finish(); return }
        began = true
        guardStarted = true
        ClusterGuardService.start(this)
        val bound = runCatching {
            bindService(Intent(this, ClusterGuardService::class.java), guardConnection, BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) {
            finish()
            return
        }
        guardBound = true
        handler.postDelayed(bindTimeout, 3_000L)
    }

    /** Превью показываем только после привязки к сторожу (без файлового heartbeat). */
    private fun showPreview(preview: Boolean) {
        setContent {
            EvoTheme {
                LaunchedEffect(Unit) {
                    delay(if (preview) 180_000 else 10 * 60_000)
                    finish()
                }
                ClusterPreview(showZones = preview)
            }
        }
    }

    override fun onDestroy() {
        // Не только isFinishing: при пересоздании (смена конфигурации) новый экземпляр
        // видит savedInstanceState и сразу закрывается, сессию не продолжает. Без
        // endClean здесь она осталась бы RUNNING, удары бы прекратились, и сторож
        // засчитал бы падение и убил основной процесс.
        handler.removeCallbacks(beat)
        handler.removeCallbacks(bindTimeout)
        if (began) {
            ClusterSafety.endClean(this)
            began = false
        }
        guard?.let { m ->
            runCatching { m.send(Message.obtain(null, ClusterGuardService.MSG_BYE)) }
        }
        guardDeath?.let { d -> guardBinder?.let { b -> runCatching { b.unlinkToDeath(d, 0) } } }
        guardDeath = null
        guardBinder = null
        val connected = guard != null
        guard = null
        if (guardBound) {
            runCatching { unbindService(guardConnection) }
            guardBound = false
        }
        if (guardStarted) {
            ClusterGuardService.stop(this, connected)
            guardStarted = false
        }
        if (sessionOpen) {
            ClusterOverlayService.sessionOpen = false
            sessionOpen = false
        }
        if (vehicleHeld) {
            VehicleGateway.stop(VEHICLE_OWNER)
            vehicleHeld = false
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PREVIEW = "preview"
        private const val VEHICLE_OWNER = "cluster-preview"
    }
}

@Composable
private fun ClusterPreview(showZones: Boolean) {
    val ctx = LocalContext.current
    val widgets = remember {
        ClusterLayoutStore(ctx, com.evolute.evodeck.profile.ProfileStore.active(ctx).id).load()
    }
    val skin = remember { ClusterOverlayService.currentSkin(ctx) }
    // Только пока окно STARTED: в фоне не рекомпозируем (docs/CPU-LOAD.md).
    val vehicle by VehicleGateway.state.collectAsStateWhenStarted()
    val autoStop by BrakeLightRuntime.status.collectAsState()
    val fogStop by FogBrakeRuntime.status.collectAsState()
    val time by produceState("--:--") {
        while (true) {
            value = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
            delay(10_000)
        }
    }
    val spec = LayoutSpec.CLUSTER
    val scale = remember { ClusterOverlayService.scale(ctx) }
    val fogLamp = (vehicle.raw[VehicleGateway.FOG_STATUS_ID] ?: vehicle.raw[VehicleGateway.FOG_LAMP_ID])?.let { it != 0.0 }
    val data = clusterData(vehicle, time, BrakeFrame.feature(fogLamp, fogStop.clusterNote, autoStop.clusterNote))

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            if (!showZones) return@Canvas
            val kx = size.width / spec.width
            val ky = size.height / spec.height
            spec.forbidden.forEach { z ->
                drawRect(
                    color = EvoDanger.copy(alpha = 0.18f),
                    topLeft = Offset(z.left * kx, z.top * ky),
                    size = androidx.compose.ui.geometry.Size(z.width * kx, z.height * ky)
                )
            }
            spec.allowed.forEach { z ->
                drawRect(
                    color = EvoAccent.copy(alpha = 0.35f),
                    topLeft = Offset(z.left * kx, z.top * ky),
                    size = androidx.compose.ui.geometry.Size(z.width * kx, z.height * ky),
                    style = Stroke(2f)
                )
            }
        }

        // Отключённые в редакторе виджеты на приборку не выводятся — и в превью тоже.
        widgets.filter { it.enabled }.forEach { w ->
            val sr = ClusterScale.effective(w.rect, scale, w.scale)
            ClusterCard(
                ClusterCardContent.of(w.kind, data), sr.width, sr.height, w.animated,
                Modifier
                    .offset(x = maxWidth * (sr.left / spec.width.toFloat()), y = maxHeight * (sr.top / spec.height.toFloat()))
                    .size(width = maxWidth * (sr.width / spec.width.toFloat()), height = maxHeight * (sr.height / spec.height.toFloat())),
                skin
            )
        }
    }
}
