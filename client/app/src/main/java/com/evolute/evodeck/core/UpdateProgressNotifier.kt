package com.evolute.evodeck.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.evolute.evodeck.DashboardActivity

/**
 * Уведомление в шторке/статус-баре с прогрессом OTA. Видно, даже если пользователь
 * ушёл из EvoDeck. канал и id — не пересекается с ScreenDimService/WheelKeyService.
 * POST_NOTIFICATIONS на Android 11 не нужен; на 13+ без разрешения notify тихо игнорируется.
 */
class UpdateProgressNotifier(ctx: Context) {
    private val app = ctx.applicationContext
    private val nm: NotificationManager? = app.getSystemService(NotificationManager::class.java)

    fun show(s: UpdateState) {
        val n = nm ?: return
        runCatching {
            ensureChannel(n)
            if (s.finished) {
                n.cancel(ID_PROGRESS)
                if (s.stage == UpdateStage.ERROR) n.notify(ID_RESULT, result(s, error = true))
                return
            }
            n.notify(ID_PROGRESS, progress(s))
        }
    }

    fun cancel() {
        runCatching { nm?.cancel(ID_PROGRESS) }
    }

    /** После замены пакета: убрать «зависшее» ongoing-уведомление и сообщить версию. */
    fun installed(versionName: String) {
        val n = nm ?: return
        runCatching {
            ensureChannel(n)
            n.cancel(ID_PROGRESS)
            n.notify(ID_RESULT, result(UpdateState(versionName, UpdateStage.DONE), error = false))
        }
    }

    private fun progress(s: UpdateState): Notification {
        val pct = s.percent
        return builder()
            .setContentTitle(UpdateProgressFormat.title(s))
            .setContentText(UpdateProgressFormat.line(s).replaceFirstChar { it.uppercase() })
            .setSubText(UpdateProgressFormat.stepText(s.stage))
            .setSmallIcon(
                if (s.stage == UpdateStage.DOWNLOAD) android.R.drawable.stat_sys_download
                else android.R.drawable.stat_sys_download_done
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setProgress(100, pct ?: 0, pct == null)
            .setContentIntent(openApp())
            .build()
    }

    private fun result(s: UpdateState, error: Boolean): Notification =
        builder()
            .setContentTitle(if (error) "Обновление EvoDeck не удалось" else "EvoDeck обновлён до ${s.version}")
            .setContentText(if (error) UpdateProgressFormat.line(s) else "Нажмите, чтобы открыть")
            .setSmallIcon(if (error) android.R.drawable.stat_notify_error else android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .apply { if (Build.VERSION.SDK_INT >= 26) setTimeoutAfter(RESULT_TIMEOUT_MS) }
            .build()

    @Suppress("DEPRECATION")
    private fun builder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(app, CHANNEL) else Notification.Builder(app)

    private fun openApp(): PendingIntent {
        val i = Intent(app, DashboardActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            app, ID_PROGRESS, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureChannel(n: NotificationManager) {
        if (Build.VERSION.SDK_INT < 26) return
        if (n.getNotificationChannel(CHANNEL) != null) return
        n.createNotificationChannel(
            NotificationChannel(CHANNEL, "Обновление EvoDeck", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Прогресс скачивания и установки обновления EvoDeck"
                setShowBadge(false)
            }
        )
    }

    companion object {
        const val CHANNEL = "evodeck_update"
        const val ID_PROGRESS = 0x0E70
        const val ID_RESULT = 0x0E71
        private const val RESULT_TIMEOUT_MS = 120_000L
    }
}
