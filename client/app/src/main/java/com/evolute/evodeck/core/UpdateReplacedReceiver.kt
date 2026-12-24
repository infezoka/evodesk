package com.evolute.evodeck.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.evolute.evodeck.DashboardActivity
import com.evolute.evodeck.core.dim.ScreenDim

/**
 * MY_PACKAGE_REPLACED: самообновление убивает процесс на этапе «Установка», поэтому
 * ongoing-уведомление прогресса и диалог не успевают закрыться. Здесь (уже в новой
 * версии) снимаем уведомление, пишем журнал и, если обновление запускали мы сами
 * (свежий маркер), поднимаем Dashboard обратно. См. docs/OTA.md.
 */
class UpdateReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        runCatching { Journal.attach(context) }
        // Обновление убило слой затемнения вместе с процессом, а открывается после него Dashboard, не главный экран.
        runCatching { ScreenDim.restore(context.applicationContext, ScreenDim.RESTORE_START) }
        val relaunch = runCatching { UpdateSession.onPackageReplaced(context) }.getOrDefault(false)
        if (relaunch) {
            // Фоновый старт Activity на Android 10+ разрешён при SYSTEM_ALERT_WINDOW; иначе
            // остаётся уведомление «EvoDeck обновлён» с переходом в приложение.
            runCatching {
                context.startActivity(
                    Intent(context, DashboardActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            }.onFailure { Journal.line("Обновление: перезапуск Dashboard не удался: ${it.message}") }
        }
        runCatching { Journal.flushNow() }
    }
}
