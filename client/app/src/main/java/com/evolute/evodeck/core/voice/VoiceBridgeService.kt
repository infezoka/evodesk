package com.evolute.evodeck.core.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import com.evolute.evodeck.DashboardActivity
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.power.PowerGate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Polls the multi-tenant relay for voice commands and executes only IDs from
 * [VoiceCommandRegistry]. It never accepts shell from the network.
 *
 * One service instance = one car/site. The site id and device token are stored
 * in [VoiceConfig]; another user's HA/server is just another pair of values.
 */
class VoiceBridgeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var running = false

    override fun onCreate() {
        super.onCreate()
        PowerGate.init(this)
        startForeground(NOTIF_ID, notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val s = VoiceConfig.load(this)
        if (!s.enabled || s.siteId.isBlank() || s.deviceToken.isBlank()) {
            stopSelf()
            return START_NOT_STICKY
        }
        runCatching { VehicleGateway.start(this, owner = FEED_OWNER) }
        startLoop()
        return START_STICKY
    }

    private fun startLoop() {
        if (running) return
        running = true
        scope.launch {
            while (isActive && running) {
                // Сон ГУ: не дёргаем сеть каждые 1.5 с, ждём пробуждения (docs/SLEEP-FIX.md).
                if (!PowerGate.awake.value) {
                    Journal.line("VoiceBridge: сон, опрос на паузе")
                    PowerGate.awake.first { it }
                    continue
                }
                val s = VoiceConfig.load(this@VoiceBridgeService)
                if (!s.enabled || s.siteId.isBlank() || s.deviceToken.isBlank()) {
                    running = false
                    stopSelf()
                    break
                }
                val job = runCatching { VoiceApi.poll(this@VoiceBridgeService) }.getOrNull()
                if (job != null) {
                    val result = runCatching {
                        VoiceCommandRegistry.execute(this@VoiceBridgeService, job.command)
                    }.getOrElse {
                        Journal.err("VoiceBridge ${job.command}", it)
                        VoiceExecResult(false, "exception", it.message ?: "ошибка")
                    }
                    runCatching {
                        VoiceApi.result(
                            this@VoiceBridgeService,
                            job,
                            result.ok,
                            result.state,
                            result.message
                        )
                    }
                    Journal.line("VoiceBridge: ${job.command} -> ${if (result.ok) "OK" else result.state}")
                    delay(300)
                } else {
                    delay(1_500)
                }
            }
        }
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        runCatching { VehicleGateway.stop(FEED_OWNER) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Голосовой мост", NotificationManager.IMPORTANCE_LOW)
                        .apply { description = "Ожидание команд от Home Assistant" }
                )
            }
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, DashboardActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("EvoDeck: голосовой мост")
            .setContentText("Ожидание команд Home Assistant")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "voice_bridge"
        private const val NOTIF_ID = 4202
        private const val FEED_OWNER = "voice-bridge"

        fun start(ctx: Context) {
            val s = VoiceConfig.load(ctx)
            if (!s.enabled || s.siteId.isBlank() || s.deviceToken.isBlank()) {
                stop(ctx)
                return
            }
            val i = Intent(ctx, VoiceBridgeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, VoiceBridgeService::class.java))
        }

        fun refresh(ctx: Context) {
            if (VoiceConfig.isConfigured(ctx)) start(ctx) else stop(ctx)
        }
    }
}
