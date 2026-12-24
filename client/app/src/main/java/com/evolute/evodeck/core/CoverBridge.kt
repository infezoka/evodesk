package com.evolute.evodeck.core

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.evolute.evodeck.core.keep.KeeperPlan
import com.evolute.evodeck.core.power.PowerGate
import java.io.File
import kotlin.concurrent.thread

/**
 * «Обложка трека на приборке» (`cluster_cover`): штатная карточка
 * `com.seres.media.listen` (source 90) наполняется нативным хуком
 * `evo-coverhook64.so` (docs/CLUSTER-MEDIA-COVER.md §11). Карточка
 * EvoDeck на приборке больше не рисуется; переключатель — в редакторе приборки.
 *
 * Тумблер `features/f_cluster_cover` (по умолчанию вкл.). `apply` — вкл/выкл
 * скриптом `evo-cover-apply.sh`; `ensure` — повторная инъекция/флаг (после
 * перезапуска media.listen); `onMedia` — не чаще [MIN_INTERVAL_MS] при смене трека.
 */
object CoverBridge {

    const val FEATURE_ID = "cluster_cover"
    const val SCRIPT = "evo-cover-apply.sh"
    const val PREF_FILE = "features"
    const val PREF_KEY = "f_$FEATURE_ID"
    const val DEFAULT_ON = true

    /** Не чаще этого интервала: проверка/инъекция хука по событиям медиа. */
    const val MIN_INTERVAL_MS = 45_000L

    private const val LOG_MAX = 32 * 1024L

    @Volatile private var lastEnsureAt = 0L
    @Volatile private var running = false
    @Volatile private var lastTrack: String? = null

    fun isEnabled(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        return CoverBridgePolicy.enabledFrom(if (p.contains(PREF_KEY)) p.getBoolean(PREF_KEY, DEFAULT_ON) else null)
    }

    /** Применить тумблер: сохранить и включить/выключить хук штатной карточки. */
    fun apply(ctx: Context, on: Boolean, reason: String = "toggle"): String {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putBoolean(PREF_KEY, on).apply()
        val out = runCatching {
            Applier.applyScript(app, SCRIPT, if (on) "on" else "off")
                .lines().lastOrNull { it.isNotBlank() } ?: "OK"
        }.getOrElse { "ошибка: ${it.message ?: it.javaClass.simpleName}" }
        log(app, "$reason on=$on: $out")
        return out
    }

    /** Проверить/поднять хук штатной карточки. */
    fun ensure(ctx: Context, reason: String): String? {
        val app = ctx.applicationContext
        if (!isMainProcess(app)) return null
        lastEnsureAt = SystemClock.elapsedRealtime()
        if (!isEnabled(app)) return null
        val out = runCatching {
            // ensure — это «включить», а не «применить статус»: файл статуса после
            // перезагрузки/очистки может быть пуст или off, а тумблер в prefs — on.
            KeeperPlan.applyUnlessOff(
                { isEnabled(app) },
                { Applier.applyScript(app, SCRIPT, "on").lines().lastOrNull { it.isNotBlank() } ?: "OK" },
                { Applier.applyScript(app, SCRIPT, "off") }
            ) ?: return null
        }.getOrElse { "ошибка: ${it.message ?: it.javaClass.simpleName}" }
        log(app, "$reason: $out")
        return out
    }

    /** Не чаще [MIN_INTERVAL_MS]. */
    fun ensureAsync(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        if (!CoverBridgePolicy.shouldEnsure(isEnabled(app), running, lastEnsureAt,
                SystemClock.elapsedRealtime(), MIN_INTERVAL_MS,
                PowerGate.screenOnFlow.value)) return
        if (!isMainProcess(app)) return
        running = true
        lastEnsureAt = SystemClock.elapsedRealtime()
        thread(name = "evodeck-cover", isDaemon = true) {
            try {
                ensure(app, reason)
            } finally {
                running = false
            }
        }
    }

    /** Из [MediaMonitor]: при смене локального трека обновить/проверить хук. */
    fun onMedia(ctx: Context, pkg: String?, title: String?, playing: Boolean) {
        if (!CoverBridgePolicy.isLocalPlayer(pkg) || !playing) return
        val track = "$pkg|$title"
        if (track == lastTrack) return
        lastTrack = track
        ensureAsync(ctx, "media $pkg")
    }

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "cover-bridge.log")
            if (f.length() > LOG_MAX) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}

/** Чистая логика [CoverBridge] (тесты без Android). */
object CoverBridgePolicy {

    /** Нет сохранённого значения — по умолчанию включено. */
    fun enabledFrom(stored: Boolean?): Boolean = stored ?: CoverBridge.DEFAULT_ON

    fun shouldEnsure(enabled: Boolean, running: Boolean, lastAt: Long, now: Long, minIntervalMs: Long,
                     screenOn: Boolean = true): Boolean =
        enabled && screenOn && !running && (lastAt <= 0L || now - lastAt >= minIntervalMs)

    /** Локальный плеер: не BT-музыка телефона и не штатный com.seres.*. */
    fun isLocalPlayer(pkg: String?): Boolean =
        !pkg.isNullOrBlank() && pkg != "com.android.bluetooth" && !pkg.startsWith("com.seres.")
}
