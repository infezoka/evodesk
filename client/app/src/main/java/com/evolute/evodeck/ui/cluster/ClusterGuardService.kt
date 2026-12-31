package com.evolute.evodeck.ui.cluster

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.util.Log

/**
 * Сторож приборки.
 *
 * Overlay-режим: :cluster привязывается к сторожу и шлёт Messenger-beat каждые 500 мс.
 * Превью Activity: тоже привязывается к сторожу и шлёт Messenger-beat; файловый
 * heartbeat не используется (превью не показывается, если сторож недоступен).
 * При пропаже сигнала сторож убивает процесс-владелец слоя.
 */
class ClusterGuardService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var startedAt = 0L
    private var restoring = false
    private var staleHits = 0

    private var bound = false
    private var cleanBye = false
    private var binderBeat = 0L
    private var binderPid = 0
    private var binderSince = 0L

    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_BEAT -> {
                    cleanBye = false
                    if (!bound) {
                        bound = true
                        binderSince = SystemClock.uptimeMillis()
                    }
                    binderBeat = SystemClock.uptimeMillis()
                    binderPid = msg.arg1
                }
                MSG_BYE -> { bound = false; cleanBye = true }
            }
        }
    })

    private val check = object : Runnable {
        override fun run() {
            if (restoring) return
            val now = SystemClock.uptimeMillis()

            if (bound) {
                val grace = now - startedAt < GRACE_MS || now - binderSince < GRACE_MS
                val stale = binderPid <= 0 || now - binderBeat > ClusterSafety.STALE_MS
                if (!grace && stale) {
                    staleHits++
                    if (staleHits < 2) { handler.postDelayed(this, 1_000); return }
                    restoring = true
                    Thread {
                        ClusterSafety.noteCrash(this@ClusterGuardService)
                        ClusterSafety.killPid(binderPid)
                        ClusterSafety.endCrash(this@ClusterGuardService)
                        stopSelf()
                    }.start()
                    return
                }
            } else {
                // Файлового heartbeat больше нет: ждём привязки клиента в пределах grace.
                val grace = now - startedAt < GRACE_MS
                if (grace) { handler.postDelayed(this, 1_000); return }
                stopSelf()
                return
            }
            staleHits = 0
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val ok = runCatching {
            startForeground(NOTIF_ID, notification())
            true
        }.getOrDefault(false)
        if (!ok) {
            Log.e(TAG, "startForeground failed; stop")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startedAt = SystemClock.uptimeMillis()
        handler.removeCallbacks(check)
        handler.postDelayed(check, 1_000)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        cleanBye = false
        return messenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // Восстановление уже засчитало это зависание (noteCrash в потоке check):
        // отвязка от убитого :cluster — то же событие, второе падение не пишем.
        if (restoring) {
            bound = false
            handler.removeCallbacks(check)
            return false
        }
        bound = false
        // Если клиент ушёл не через чистый endClean/MSG_BYE — это сбой.
        if (!cleanBye && ClusterSafety.lastBeat(this) != -1L) {
            ClusterSafety.noteCrash(this)
            ClusterSafety.endCrash(this)
        }
        cleanBye = false
        handler.removeCallbacks(check)
        stopSelf()
        return false
    }

    override fun onDestroy() {
        handler.removeCallbacks(check)
        super.onDestroy()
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
                .setContentText("Сторож активен: при сбое вернёт штатную приборку")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("EvoDeck на приборке")
                .setContentText("Сторож активен")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .build()
        }
    }

    companion object {
        const val MSG_BEAT = 1
        const val MSG_BYE = 2
        private const val TAG = "ClusterGuard"
        private const val CHANNEL = "evodeck_cluster_guard"
        private const val NOTIF_ID = 4181
        private const val GRACE_MS = 6_000L

        fun start(ctx: android.content.Context) {
            val i = Intent(ctx, ClusterGuardService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: android.content.Context) {
            ctx.stopService(Intent(ctx, ClusterGuardService::class.java))
        }
    }
}
