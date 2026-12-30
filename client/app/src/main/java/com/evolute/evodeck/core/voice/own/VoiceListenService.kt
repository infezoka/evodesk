package com.evolute.evodeck.core.voice.own

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.BinderCmd
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Право писать с микрофона из фона. Android 11 даёт голос только службе с типом `microphone`, причём запущенной, пока видно окно приложения
 * (AppOpsService, docs/VOICE-OWN.md): поэтому сначала окно «Слушаю», потом служба. Живёт одну фразу.
 */
class VoiceListenService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(ID, notification())
        }
        failure = ok.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
        up?.countDown()
        // Фраза кончилась раньше, чем служба поднялась.
        if (!wanted || ok.isFailure) stopSelf()
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Голос EvoDeck", NotificationManager.IMPORTANCE_LOW))
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("EvoDeck слушает команду").setOngoing(true).build()
    }

    companion object {
        private const val ID = 231
        private const val CHANNEL = "own_voice"
        private const val START_MS = 3_000L

        @Volatile private var wanted = false
        @Volatile private var failure: String? = null
        @Volatile private var up: CountDownLatch? = null

        /** Поднять и дождаться. null — готово. Не с main. */
        fun begin(ctx: Context): String? = begin { ctx.startForegroundService(Intent(ctx, VoiceListenService::class.java)) }

        /** Через root ADB: система доверяет запуску от root и без видимого окна. */
        fun beginAsRoot(ctx: Context): String? = begin {
            Applier.shell(ctx, BinderCmd.line("am start-foreground-service -n ${ctx.packageName}/${VoiceListenService::class.java.name}"))
        }

        private fun begin(start: () -> Unit): String? {
            val ready = CountDownLatch(1)
            failure = null
            wanted = true
            up = ready
            runCatching(start).exceptionOrNull()?.let { return "служба микрофона не запустилась: ${it.message ?: it.javaClass.simpleName}" }
            return if (ready.await(START_MS, TimeUnit.MILLISECONDS)) failure?.let { "служба микрофона не запустилась: $it" } else "служба микрофона не ответила"
        }

        fun end(ctx: Context) {
            wanted = false
            // Ещё не поднялась — остановит себя сама: stopService до startForeground уронил бы процесс.
            if (up?.count == 0L) runCatching { ctx.stopService(Intent(ctx, VoiceListenService::class.java)) }
        }
    }
}
