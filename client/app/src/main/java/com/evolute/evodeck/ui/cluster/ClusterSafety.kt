package com.evolute.evodeck.ui.cluster

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import java.io.File

/**
 * Правила безопасного показа приборки.
 *
 * Состояние хранится в файлах (SharedPreferences между процессами не синхронизируются).
 * Время — SystemClock.uptimeMillis(): не зависит от перевода часов и не идёт во сне,
 * поэтому ACC off не считается падением.
 *
 * Маркеры heartbeat:
 *   число  — последний удар (uptimeMillis)
 *   -1     — слой закрыт корректно, возврат не нужен
 *   0/нет  — сессия не начиналась
 */
object ClusterSafety {

    const val DISPLAY_ID = 1
    const val STALE_MS = 4_000L
    const val TARGET_CLUSTER = "com.evolute.evodeck:cluster"

    private fun state(ctx: Context) = ClusterSafetyState(
        ctx.filesDir,
        uptime = { SystemClock.uptimeMillis() },
        bootId = { bootId(ctx) },
        appStamp = { appStamp(ctx) }
    )

    /** Метка установленного APK: меняется при любой переустановке, даже той же версии. */
    @Suppress("DEPRECATION")
    private fun appStamp(ctx: Context): String = runCatching {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        "$code:${pi.lastUpdateTime}"
    }.getOrDefault("")

    /** Идентификатор текущей загрузки: BOOT_COUNT из Settings.Global, иначе boot_id ядра. */
    fun bootId(ctx: Context): String {
        val count = runCatching {
            android.provider.Settings.Global.getInt(
                ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1
            )
        }.getOrDefault(-1)
        if (count >= 0) return "bc:$count"
        val raw = runCatching { File("/proc/sys/kernel/random/boot_id").readText().trim() }
            .getOrDefault("")
        return if (raw.isNotEmpty()) "id:$raw" else ""
    }

    /**
     * Была ли предыдущая сессия до перезагрузки. Чистая логика для тестов:
     * смена BOOT_COUNT/boot_id — точный признак; uptime < started — запасной для старых файлов.
     */
    fun rebootedBetween(prevBoot: String, curBoot: String, startedUptime: Long, nowUptime: Long): Boolean {
        if (prevBoot.isNotEmpty() && curBoot.isNotEmpty() && prevBoot != curBoot) return true
        return startedUptime > 0 && nowUptime < startedUptime
    }

    // ---- heartbeat

    fun beat(ctx: Context) {
        state(ctx).write(ClusterSafetyState.BEAT, SystemClock.uptimeMillis().toString())
    }

    fun lastBeat(ctx: Context): Long = state(ctx).read(ClusterSafetyState.BEAT).toLongOrNull() ?: 0L

    // ---- режим

    fun isEnabled(ctx: Context): Boolean = state(ctx).isEnabled()

    fun isSessionOpen(ctx: Context): Boolean = state(ctx).isSessionOpen()

    /** Слой заблокирован после падений/ребутов; снимает только [enableManually]. */
    fun isBlocked(ctx: Context): Boolean = state(ctx).isBlocked()

    /** Какой процесс должен убивать сторож: основной (превью) или :cluster (overlay). */
    fun setTarget(ctx: Context, processName: String) {
        state(ctx).write(ClusterSafetyState.TARGET, processName)
    }

    fun target(ctx: Context): String =
        state(ctx).read(ClusterSafetyState.TARGET).ifBlank { ctx.packageName }

    // ---- сессия и падения (логика — [ClusterSafetyState])

    fun begin(ctx: Context): Boolean {
        val ok = state(ctx).begin()
        if (ok) state(ctx).write(ClusterSafetyState.BEAT, "0")
        return ok
    }

    /** Слой проработал [ClusterSafetyState.STABLE_MS]: последующий ребут — не его вина. */
    fun markStable(ctx: Context) = state(ctx).markStable()

    /** Единственный штатный путь снятия блокировки: пользователь сам нажал «Запустить приборку». */
    fun enableManually(ctx: Context) = state(ctx).enableManually()

    /** [began] — begin() этой сессии вернул true; иначе счётчики не трогаем. */
    fun endClean(ctx: Context, began: Boolean = true) = state(ctx).endClean(began)

    /** Завершает аварийную сессию, сохраняя счётчик падений. */
    fun endCrash(ctx: Context) = state(ctx).endCrash()

    fun noteCrash(ctx: Context) = state(ctx).noteCrash()

    // ---- возврат штатного слоя

    /**
     * Блокирующий вызов. Только из рабочего потока.
     * Убивает процесс-владелец слоя EvoDeck: окна и Activity исчезают, система
     * показывает предыдущий слой. Для превью это основной процесс, для overlay —
     * com.evolute.evodeck:cluster.
     */
    fun restore(ctx: Context, processName: String = ctx.packageName): Boolean {
        killProcess(ctx, processName)
        repeat(10) {
            if (!isProcessAlive(ctx, processName)) return true
            Thread.sleep(200)
        }
        return !isProcessAlive(ctx, processName)
    }

    fun isProcessAlive(ctx: Context, processName: String): Boolean = runCatching {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return false
        am.runningAppProcesses?.any { it.processName == processName } == true
    }.getOrDefault(false)

    fun killProcess(ctx: Context, processName: String) {
        runCatching {
            val am = ctx.getSystemService(ActivityManager::class.java) ?: return
            val self = Process.myPid()
            am.runningAppProcesses
                ?.firstOrNull { it.processName == processName }
                ?.takeIf { it.pid != self }
                ?.let { Process.killProcess(it.pid) }
        }
    }

    fun killPid(pid: Int) {
        if (pid > 0 && pid != Process.myPid()) runCatching { Process.killProcess(pid) }
    }

    /** Проверяет, что сторож реально поднялся (для режима длительного показа). */
    fun isGuardRunning(ctx: Context): Boolean = runCatching {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        am.getRunningServices(50).any {
            it.service.packageName == ctx.packageName &&
                it.service.className.endsWith("ClusterGuardService")
        }
    }.getOrDefault(false)
}
