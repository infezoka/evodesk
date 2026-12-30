package com.evolute.evodeck

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.UserManager
import com.evolute.evodeck.core.keep.FeatureKeeper

/**
 * Хранитель включённых функций стартует при любом подъёме основного процесса:
 * после обновления APK, LMK или запуска сервиса системой. В `:cluster`
 * [FeatureKeeper.start] сам делает no-op.
 *
 * На ранней загрузке (uptime < 120 с) отсюда хранитель не стартует: его запускают
 * BootReceiver в конце своей цепочки или HomeActivity.onResume, если экран открылся
 * раньше (ранний SelfLaunch); повторный старт — no-op. EvoApplication нужен для
 * подъёма процесса позже: LMK, обновление APK, запуск сервиса системой.
 */
class EvoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Для сводки «чёрного экрана» в пакете логов: читается только при его сборке.
        com.evolute.evodeck.core.ScreenDiag.own = {
            val panel = com.evolute.evodeck.core.quick.ScreenBrightness.panel(this)
            com.evolute.evodeck.core.ScreenDiag.Own(
                overlayAllowed = com.evolute.evodeck.core.dim.ScreenDim.canOverlay(this),
                dimPercent = com.evolute.evodeck.core.dim.ScreenDim.load(this),
                panelPercent = panel.percent,
                panelOn = panel.on,
                panelRaw = panel.raw
            )
        }
        com.evolute.evodeck.core.VoiceDiag.want = { com.evolute.evodeck.core.MuteVoiceBridge.want(this) }
        // Выбор голосовых подсказок: миграция прежнего тумблера раньше хранителя и экранов.
        whenUnlocked { com.evolute.evodeck.core.CarVoiceBridge.init(this) }
        whenUnlocked { com.evolute.evodeck.core.MuteVoiceBridge.init(this) }
        // Повреждённый evo.dex чиним сразу, а не после падения EvoCar. В фоне; в `:cluster` и `:guard` — no-op.
        whenUnlocked { com.evolute.evodeck.core.EvoDexGuard.start(this) }
        // Пакеты логов, которые не ушли: только в основном процессе, в `:cluster` и `:guard` не нужны.
        if (android.os.Build.VERSION.SDK_INT < 28 || getProcessName() == packageName) {
            whenUnlocked { com.evolute.evodeck.core.LogUploader.attach(this) }
        }
        // Раньше двух минут хранителя поднимает BootReceiver. Процесс, стартовавший после него (обновление сразу после
        // загрузки, LMK), остался бы без хранителя до открытия EvoDeck — догоняем на том же пороге; повтор безвреден.
        val calm = CALM_UPTIME_MS - SystemClock.uptimeMillis()
        if (calm <= 0L) runCatching { FeatureKeeper.start(this) }
        else Handler(Looper.getMainLooper()).postDelayed({ whenUnlocked { FeatureKeeper.start(this) } }, calm)
        // «Авто EvoDeck» климата: по умолчанию выключено, раннюю загрузку пережидает само. До разблокировки
        // (процесс поднят по LOCKED_BOOT_COMPLETED) настройки не читаются — запускаем, когда откроются.
        whenUnlocked { com.evolute.evodeck.core.climate.EvoClimateAutoRuntime.start(this) }
        // Один раз после установки или обновления: лаунчер перечитывает перечень приложений.
        whenUnlocked { com.evolute.evodeck.core.LauncherRefresh.start(this) }
    }

    private companion object {
        const val CALM_UPTIME_MS = 120_000L
    }

    private fun whenUnlocked(block: () -> Unit) {
        val unlocked = runCatching { getSystemService(UserManager::class.java).isUserUnlocked }.getOrDefault(true)
        if (unlocked) {
            runCatching(block)
            return
        }
        runCatching {
            registerReceiver(object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    runCatching { unregisterReceiver(this) }
                    runCatching(block)
                }
            }, IntentFilter(Intent.ACTION_USER_UNLOCKED))
        }
    }
}
