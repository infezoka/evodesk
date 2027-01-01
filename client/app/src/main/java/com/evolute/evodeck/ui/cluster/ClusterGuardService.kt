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
                    val now = SystemClock.uptimeMillis()
                    if (!bound) {
                        bound = true
                        binderSince = now
                        staleHits = 0
                        // Первый сигнал мог опоздать к grace: без возобновления опроса
                        // сторож оставался бы привязанным, но больше не проверял слой.
                        handler.removeCallbacks(check)
                        if (!restoring) handler.postDelayed(check, 1_000)
                    }
                    binderBeat = now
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
            val decision = ClusterGuardPolicy.decide(
                ClusterGuardPolicy.State(
                    now = now,
                    startedAt = startedAt,
                    bound = bound,
                    cleanBye = cleanBye,
                    binderSince = binderSince,
                    binderBeat = binderBeat,
                    binderPid = binderPid,
                    staleHits = staleHits,
                    sessionOpen = ClusterSafety.isSessionOpen(this@ClusterGuardService)
                )
            )
            staleHits = decision.staleHits
            when (decision.action) {
                ClusterGuardPolicy.Action.WAIT -> handler.postDelayed(this, decision.delayMs)
                ClusterGuardPolicy.Action.STOP -> stopSelf()
                ClusterGuardPolicy.Action.RESTORE_PID -> {
                    restoring = true
                    val pid = binderPid
                    Thread {
                        ClusterSafety.noteCrash(this@ClusterGuardService)
                        ClusterSafety.killPid(pid)
                        ClusterSafety.endCrash(this@ClusterGuardService)
                        stopSelf()
                    }.start()
                }
                ClusterGuardPolicy.Action.RESTORE_TARGET -> {
                    restoring = true
                    Thread {
                        ClusterSafety.noteCrash(this@ClusterGuardService)
                        ClusterSafety.restore(this@ClusterGuardService, ClusterSafety.target(this@ClusterGuardService))
                        ClusterSafety.endCrash(this@ClusterGuardService)
                        stopSelf()
                    }.start()
                }
            }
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
        if (ClusterGuardPolicy.noteCrashOnUnbind(restoring, cleanBye, ClusterSafety.lastBeat(this))) {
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

        fun start(ctx: android.content.Context) {
            val i = Intent(ctx, ClusterGuardService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /**
         * [connected] — к сторожу успели привязаться. Если нет, он мог ещё не вызвать startForeground, и остановка уронила бы
         * его процесс (RemoteServiceException, было на машине 02.01.2027). Тогда не трогаем: без открытой сессии сторож через
         * [ClusterGuardPolicy.GRACE_MS] остановится сам, поэтому сессию закрываем до этого вызова.
         */
        fun stop(ctx: android.content.Context, connected: Boolean) {
            if (!connected) return
            ctx.stopService(Intent(ctx, ClusterGuardService::class.java))
        }
    }
}
