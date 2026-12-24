package com.evolute.fogbrake

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.evolute.fogbrake.engine.notificationText
import com.evolute.fogbrake.engine.notificationTexts
import com.evolute.fogbrake.power.PowerWatch

class FogBrakeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var statusJob: Job? = null
    private var powerJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, notification("Автоматика задних ПТФ работает"))
        statusJob = scope.launch {
            // Статус меняется с каждым кадром (detail), текст уведомления — редко.
            notificationTexts(FogBrakeEngine.status) { FogBrakeEngine.isSleeping }
                .collect { updateNotification(it) }
        }
        // Сон ГУ (docs/SLEEP-FIX.md): при ACC off/погашенном экране мост и тикеры
        // стоят, сервис живёт без wakelock'ов и ничего не опрашивает.
        PowerWatch.speedSource = { FogBrakeEngine.speedForPower() }
        PowerWatch.init(this)
        powerJob = scope.launch {
            PowerWatch.awake.drop(1).collect { awake ->
                // Запись в мост (лампа OFF, quit) — сокет, не на главном потоке.
                withContext(Dispatchers.IO) {
                    if (awake) {
                        FogBrakeEngine.wake(this@FogBrakeService)
                    } else {
                        FogBrakeEngine.sleep()
                    }
                }
                updateNotification(
                    notificationText(FogBrakeEngine.isSleeping, FogBrakeEngine.status.value)
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                FogBrakeEngine.stop()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> if (!FogBrakeEngine.start(this)) {
                // Автоматика выключена (master/соглашение/подпись), а сервис подняли
                // обновление (am start-foreground-service), sticky-рестарт или ребут:
                // не держим пустой foreground-сервис с уведомлением «выкл.». startId —
                // чтобы не погасить сервис, если следом уже пришёл старт с включённой автоматикой.
                stopSelf(startId)
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        powerJob?.cancel()
        statusJob?.cancel()
        scope.cancel()
        FogBrakeEngine.stop()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL,
            "FogBrake",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Автоматика задних противотуманных фонарей"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    /** Последний показанный текст: notify() только при его смене. */
    private var shownText: String? = null

    private fun updateNotification(text: String) {
        if (text == shownText) return
        shownText = text
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, notification(text))
        }
    }

    private fun notification(text: String): Notification {
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("FogBrake")
            .setContentText(text.take(120))
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CHANNEL = "fogbrake"
        const val NOTIF_ID = 41
        const val ACTION_STOP = "com.evolute.fogbrake.STOP"

        fun start(ctx: Context) {
            val i = Intent(ctx, FogBrakeService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (t: Throwable) {
                // Some OEM builds reject a background FGS start; try the plain
                // service path as a fallback instead of dying silently.
                android.util.Log.w("FogBrake", "startForegroundService failed: ${t.message}")
                runCatching { ctx.startService(i) }
            }
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, FogBrakeService::class.java).setAction(ACTION_STOP)
            ctx.startService(i)
        }
    }
}
