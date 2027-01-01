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

    enum class CoverMode(val pref: String) { STOCK("stock"), EVODECK("evodeck"), HIDDEN("hidden") }

    const val FEATURE_ID = "cluster_cover"
    const val PREF_MODE = "cover_mode"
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
    @Volatile private var lastEnsureOut: String? = null

    fun mode(ctx: Context): CoverMode {
        val app = ctx.applicationContext
        val p = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val stored = p.getString(PREF_MODE, null)
        val legacy = if (p.contains(PREF_KEY)) p.getBoolean(PREF_KEY, DEFAULT_ON) else null
        if (isMainProcess(app) && (stored == null || CoverMode.values().none { it.pref == stored })) {
            return canonicalizeMode(app)
        }
        return CoverBridgePolicy.modeFrom(stored, legacy)
    }

    /** Канонизирует/мигрирует режим; вызывать только в основном процессе. */
    private fun canonicalizeMode(ctx: Context): CoverMode {
        val app = ctx.applicationContext
        val p = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val stored = p.getString(PREF_MODE, null)
        val legacy = if (p.contains(PREF_KEY)) p.getBoolean(PREF_KEY, DEFAULT_ON) else null
        val status = if (stored == null && legacy == null) {
            runCatching {
                File("/data/local/tmp/evodeck/apply/status-cluster_cover").readText().trim()
            }.getOrNull()
        } else null
        val mode = CoverBridgePolicy.modeFrom(stored, legacy, status)
        if (stored != mode.pref || legacy != (mode != CoverMode.STOCK)) {
            p.edit().putString(PREF_MODE, mode.pref).putBoolean(PREF_KEY, mode != CoverMode.STOCK).apply()
        }
        return mode
    }

    fun isEnabled(ctx: Context): Boolean = mode(ctx) != CoverMode.STOCK

    fun nextMode(mode: CoverMode): CoverMode = when (mode) {
        CoverMode.STOCK -> CoverMode.EVODECK
        CoverMode.EVODECK -> CoverMode.HIDDEN
        CoverMode.HIDDEN -> CoverMode.STOCK
    }

    fun label(mode: CoverMode): String = when (mode) {
        CoverMode.STOCK -> "Штатная"
        CoverMode.EVODECK -> "EvoDeck"
        CoverMode.HIDDEN -> "Скрыта"
    }

    /** Совместимость со старым API/Applier: on → evodeck, off → stock. */
    fun apply(ctx: Context, on: Boolean, reason: String = "toggle"): String =
        applyMode(ctx, CoverBridgePolicy.modeForToggle(mode(ctx), on), reason)

    /** Применить режим: сначала скрипт, затем сохранить prefs (при ошибке состояние не меняем). */
    fun applyMode(ctx: Context, mode: CoverMode, reason: String = "toggle"): String {
        val app = ctx.applicationContext
        val out = ApplyReply.result(SCRIPT, Applier.applyScript(app, SCRIPT, mode.pref))
        app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit()
            .putString(PREF_MODE, mode.pref)
            .putBoolean(PREF_KEY, mode != CoverMode.STOCK)
            .apply()
        runCatching {
            app.getSharedPreferences("cluster_overlay", Context.MODE_MULTI_PROCESS).edit()
                .putBoolean("cover", mode != CoverMode.STOCK)
                .putString("cover_mode", mode.pref)
                .apply()
        }
        lastTrack = null
        log(app, "$reason mode=${mode.pref}: $out")
        return out
    }

    /** Проверить/поднять хук штатной карточки. */
    fun ensure(ctx: Context, reason: String): String? {
        val app = ctx.applicationContext
        if (!isMainProcess(app)) return null
        lastEnsureAt = SystemClock.elapsedRealtime()
        val mode = canonicalizeMode(app)
        if (mode == CoverMode.STOCK) return null
        val out = runCatching {
            ApplyReply.result(SCRIPT, Applier.applyScript(app, SCRIPT, "apply", mode.pref))
        }.getOrElse { "ошибка: ${it.message ?: it.javaClass.simpleName}" }
        if (CoverBridgePolicy.shouldLogEnsure(lastEnsureOut, out)) {
            lastEnsureOut = out
            log(app, "$reason: $out")
        }
        return out
    }

    /** Не чаще [MIN_INTERVAL_MS]. */
    fun ensureAsync(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        if (!isMainProcess(app)) return
        val mode = canonicalizeMode(app)
        if (!CoverBridgePolicy.shouldEnsure(mode != CoverMode.STOCK, running, lastEnsureAt,
                SystemClock.elapsedRealtime(), MIN_INTERVAL_MS,
                PowerGate.screenOnFlow.value)) return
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
        val m = mode(ctx)
        if (!CoverBridgePolicy.isLocalPlayer(pkg)) return
        if (!playing) {
            lastTrack = null
            return
        }
        val track = "$pkg|$title"
        if (!CoverBridgePolicy.shouldEnsureOnMedia(m, playing, track == lastTrack)) return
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

    fun modeFrom(
        storedMode: String?,
        legacy: Boolean?,
        scriptStatus: String? = null
    ): CoverBridge.CoverMode {
        storedMode?.let { raw ->
            CoverBridge.CoverMode.values().firstOrNull { it.pref == raw }?.let { return it }
        }
        if (legacy != null) return if (legacy) CoverBridge.CoverMode.EVODECK else CoverBridge.CoverMode.STOCK
        return when (scriptStatus?.trim()?.lowercase()) {
            "on", "evodeck" -> CoverBridge.CoverMode.EVODECK
            "hidden" -> CoverBridge.CoverMode.HIDDEN
            "off", "stock" -> CoverBridge.CoverMode.STOCK
            else -> CoverBridge.CoverMode.EVODECK
        }
    }

    fun shouldEnsureOnMedia(
        mode: CoverBridge.CoverMode,
        playing: Boolean,
        sameTrack: Boolean
    ): Boolean = when (mode) {
        CoverBridge.CoverMode.STOCK -> false
        CoverBridge.CoverMode.HIDDEN -> playing && !sameTrack
        CoverBridge.CoverMode.EVODECK -> playing && !sameTrack
    }

    fun modeForToggle(current: CoverBridge.CoverMode, on: Boolean): CoverBridge.CoverMode =
        if (!on) CoverBridge.CoverMode.STOCK
        else if (current == CoverBridge.CoverMode.STOCK) CoverBridge.CoverMode.EVODECK
        else current

    fun scriptFlags(mode: CoverBridge.CoverMode): Pair<Boolean, Boolean> = when (mode) {
        CoverBridge.CoverMode.STOCK -> Pair(false, false)
        CoverBridge.CoverMode.EVODECK -> Pair(true, false)
        CoverBridge.CoverMode.HIDDEN -> Pair(false, true)
    }

    fun shouldLogEnsure(last: String?, out: String): Boolean = out != last

    fun shouldEnsure(enabled: Boolean, running: Boolean, lastAt: Long, now: Long, minIntervalMs: Long,
                     screenOn: Boolean = true): Boolean =
        enabled && screenOn && !running && (lastAt <= 0L || now - lastAt >= minIntervalMs)

    /** Локальный плеер: не BT-музыка телефона и не штатный com.seres.*. */
    fun isLocalPlayer(pkg: String?): Boolean =
        !pkg.isNullOrBlank() && pkg != "com.android.bluetooth" && !pkg.startsWith("com.seres.")
}
