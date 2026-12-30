package com.evolute.fogbrake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Автозапуск после перезагрузки ГУ.
 *
 * Поднимает foreground-сервис только если пользователь включил «Автозапуск»
 * и автоматика была включена. Все настройки читаются из Settings, поэтому
 * режим/пороги/длительность теста сохраняются.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                val st = Settings(context)
                android.util.Log.i(
                    "FogBrakeBoot",
                    "boot: master=${st.get().master} autostart=${st.autostart}"
                )
                if (st.autostart && st.get().master) {
                    runCatching { FogBrakeService.start(context) }
                        .onFailure { android.util.Log.w("FogBrakeBoot", "boot start: ${it.message}") }
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // После обновления процесс убит. На Android 12+ старт foreground-сервиса
                // из этого broadcast может быть запрещён — тогда обновление само
                // поднимает сервис через root-ADB (UpdateChecker.install).
                val st = Settings(context)
                if (st.get().master) {
                    runCatching { FogBrakeService.start(context) }
                        .onFailure { android.util.Log.w("FogBrakeBoot", "update start: ${it.message}") }
                }
            }
        }
    }
}
