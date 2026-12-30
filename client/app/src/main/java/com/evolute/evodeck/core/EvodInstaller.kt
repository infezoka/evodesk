package com.evolute.evodeck.core

import android.content.Context
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

/**
 * Установка APK через короткоживущий root-процесс `EvoInstall` (evo.dex).
 * Больше не требует AdbShell в system_server: процесс использует публичный
 * PackageInstaller, а при сбое механики — `cmd package install`.
 * Запуск и наблюдение за процессом — [EvodJob], решения по итогу — [EvodPolicy], разбор результата — [EvodResults].
 *
 * Отдельно — [reconcile]: self-update убивает процесс EvoDeck до того, как
 * `install()` дочитает результат. JSON остаётся в /data/local/tmp/evodeck,
 * и новый процесс забирает его при следующем запуске (Dashboard/boot).
 */
object EvodInstaller {

    private const val PREFS = "evod_reconcile"
    private const val KEY_SEEN = "seen"
    private const val KEY_PENDING = "pending"
    /** Когда получили неизвестный итог, `elapsedRealtime`. */
    private const val KEY_UNKNOWN_AT = "unknown_at"
    private const val MAX_PENDING = 5

    /** Задания, чей результат прямо сейчас читает `install()`; reconcile их не трогает. */
    private val activeJobs = Collections.synchronizedSet(mutableSetOf<String>())

    data class Outcome(
        val ok: Boolean,
        val code: String,
        val message: String,
        val pkg: String = "",
        val versionCode: Long = 0L,
        val versionName: String = "",
        val jobId: String = ""
    )

    /**
     * Результата evod нет, но установка могла пройти. Подтверждаем, только если PM видит
     * целевой versionCode И пакет реально менялся: до установки его не было, была другая
     * версия или сменился lastUpdateTime. Одинаковые vc и lastUpdateTime — ничего не ставилось.
     */
    internal fun timeoutVerified(
        before: InstallVerifier.PkgState?,
        now: InstallVerifier.PkgState?,
        expectedVc: Long
    ): Boolean {
        if (now == null || now.versionCode != expectedVc) return false
        if (before == null || before.versionCode != expectedVc) return true
        return before.lastUpdate.isNotBlank() && now.lastUpdate.isNotBlank() && now.lastUpdate != before.lastUpdate
    }

    private val installing = ReentrantLock()
    /** Список показанных результатов и отложенный отчёт пишут и установка, и boot, и экран. */
    private val resultsLock = Any()

    /**
     * Весь путь одного APK, включая копию на машине и системный установщик: вторая установка затёрла бы файл, который
     * читает первая. Повторный вход из того же потока разрешён.
     */
    fun <T> exclusive(block: () -> T): T {
        if (!installing.tryLock()) throw InstallUnavailable("другая установка ещё идёт")
        try {
            return block()
        } finally {
            installing.unlock()
        }
    }

    /** Живой evod прошлой попытки или прошлого процесса EvoDeck: текст отказа, null — свободно. */
    fun busy(ctx: Context, adb: Adb): String? {
        for (n in 0..1) {
            // Закончивший evod исчезает не мгновенно.
            if (n > 0) Thread.sleep(1_500)
            if (!adb.shell(EvodJob.busyCmd()).output.contains("evod-")) {
                prefs(ctx).edit().remove(KEY_UNKNOWN_AT).apply()
                return null
            }
        }
        return "предыдущая установка ещё идёт, подождите до 7 минут"
    }

    /** То же без ADB: спросить некого, поэтому после неизвестного итога ждём предельный срок жизни evod. */
    fun busyWithoutAdb(ctx: Context): String? {
        val left = EvodPolicy.waitLeftMs(prefs(ctx).getLong(KEY_UNKNOWN_AT, 0L), SystemClock.elapsedRealtime())
        return if (left == 0L) null else "предыдущая установка могла ещё не закончиться, подождите ${(left + 59_999L) / 60_000L} мин"
    }

    /** Одна установка за раз; без подтверждённого `evo.dex` root-процесс не запускается ([EvodPolicy.run]). */
    fun install(
        ctx: Context,
        adb: Adb,
        remote: String,
        expected: InstallVerifier.ApkInfo?,
        allowDowngrade: Boolean = false,
        timeoutSec: Int = 180
    ): Outcome {
        if (!installing.tryLock()) return Outcome(false, EvodPolicy.BUSY, "другая установка ещё идёт")
        try {
            val o = try {
                installLocked(ctx, adb, remote, expected, allowDowngrade, timeoutSec)
            } catch (_: InterruptedException) {
                Outcome(false, EvodPolicy.ABORTED, "наблюдение за установкой прервано; она могла пройти — проверьте версию перед повтором")
            }
            if (!o.ok && EvodPolicy.isUnknown(o.code)) {
                prefs(ctx).edit().putLong(KEY_UNKNOWN_AT, SystemClock.elapsedRealtime()).commit()
            }
            return o
        } finally {
            installing.unlock()
        }
    }

    private fun installLocked(
        ctx: Context, adb: Adb, remote: String, expected: InstallVerifier.ApkInfo?, allowDowngrade: Boolean, timeoutSec: Int
    ): Outcome {
        val size = adb.shell("stat -c %s ${sh(remote)} 2>/dev/null").output.trim().toLongOrNull() ?: 0L
        if (size <= 0L) return Outcome(false, "INTEGRITY", "APK не читается на устройстве")
        busy(ctx, adb)?.let { return Outcome(false, EvodPolicy.BUSY, it) }

        val pkg = expected?.pkg.orEmpty()
        val vc = expected?.versionCode ?: 0L
        // Состояние пакета до установки: без него нельзя отличить «поставилось» от «та же версия
        // уже стояла» (переустановка того же vc).
        val before = expected?.let { e ->
            InstallVerifier.state(adb, e.pkg)
                // dumpsys не ответил — это не «пакета не было»: иначе уже стоявшая версия сошла бы за новую установку.
                ?: InstallVerifier.installed(ctx, e.pkg)?.let { InstallVerifier.PkgState(InstallVerifier.versionCode(it), "") }
        }
        val replaced = {
            expected != null && timeoutVerified(before, InstallVerifier.state(adb, expected.pkg), expected.versionCode)
        }
        val ids = ArrayList<String>()
        try {
            val verdict = EvodPolicy.run(
                prepare = { EvoDex.prepare(ctx, adb) },
                launch = {
                    val id = UUID.randomUUID().toString().replace("-", "").take(16)
                    activeJobs.add(id)
                    ids += id
                    val job = EvodJob(id, { cmd -> adb.shell(cmd) })
                    val args = "${sh(remote)} ${sh(job.result)} ${sh(pkg)} $vc ${sh(expected?.sha256.orEmpty())} " +
                        if (allowDowngrade) "1" else "0"
                    Journal.line("install: запускаю evod")
                    id to job.run(args, timeoutSec * 1000L)
                },
                intact = { EvoDex.intact(ctx, adb) },
                installed = {
                    // PackageManager мог не успеть: спрашиваем дважды.
                    expected != null && (0..1).any { n ->
                        if (n > 0) Thread.sleep(2_000)
                        replaced()
                    }
                },
                note = {
                    Journal.line("install: $it")
                    // Упавший процесс мог не вернуть Enforcing.
                    SelinuxWindow.restoreIfLeft(ctx, "install")
                }
            )
            return when (verdict) {
                is EvodPolicy.Verdict.Result ->
                    synchronized(resultsLock) { results(ctx, adb).finish(verdict.id, verdict.raw, pkg, vc, replaced) }
                is EvodPolicy.Verdict.Installed -> {
                    // Опоздавший JSON этого задания — уже не новость.
                    synchronized(resultsLock) { results(ctx, adb).settle(verdict.id) }
                    Outcome(true, "", "установлено (подтвердил PackageManager)", pkg, vc, jobId = verdict.id)
                }
                is EvodPolicy.Verdict.Failed -> Outcome(false, verdict.code, verdict.message, jobId = verdict.id)
            }
        } finally {
            activeJobs.removeAll(ids.toSet())
        }
    }

    /** Забытые результаты: каждый показывается один раз ([EvodResults.reconcile]). */
    fun reconcile(ctx: Context, adb: Adb, limit: Int = EvodResults.MAX_RESULTS): List<Outcome> =
        synchronized(resultsLock) { results(ctx, adb).reconcile(limit, synchronized(activeJobs) { activeJobs.toSet() }) }

    private fun results(ctx: Context, adb: Adb) = EvodResults(
        shell = { cmd -> adb.shell(cmd) },
        state = { pkg -> InstallVerifier.state(adb, pkg) },
        parse = ::parse,
        loadSeen = { prefs(ctx).getString(KEY_SEEN, "").orEmpty() },
        // commit(), а не apply(): процесс может быть убит сразу после boot-приёма.
        saveSeen = { prefs(ctx).edit().putString(KEY_SEEN, it).commit() }
    )

    private fun parse(raw: String): EvodJson? = runCatching {
        val j = JSONObject(raw)
        EvodJson(
            v = j.optInt("v", 0),
            jobId = j.optString("jobId", "").trim(),
            ok = if (j.has("ok")) j.optBoolean("ok", false) else null,
            pkg = j.optString("pkg", "").trim(),
            versionCode = j.optLong("versionCode", 0L),
            installedVersionCode = j.optLong("installedVersionCode", 0L),
            versionName = j.optString("installedVersionName", "").trim(),
            code = j.optString("code", ""),
            statusName = j.optString("statusName", ""),
            message = j.optString("message", ""),
            cmdOutput = j.optString("cmdOutput", "")
        )
    }.getOrNull()

    // ------------------------------------------------------------ pending report

    /** Результаты, которые забрал boot: показать при следующем открытии приложения. */
    fun pendingReport(ctx: Context): List<Outcome> {
        val raw = prefs(ctx).getString(KEY_PENDING, "") ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Outcome(
                    ok = o.optBoolean("ok", false),
                    code = o.optString("code", ""),
                    message = o.optString("message", ""),
                    pkg = o.optString("pkg", ""),
                    versionCode = o.optLong("versionCode", 0L),
                    versionName = o.optString("versionName", ""),
                    jobId = o.optString("jobId", "")
                )
            }
        }.getOrDefault(emptyList())
    }

    fun storePending(ctx: Context, outcomes: List<Outcome>) {
        if (outcomes.isEmpty()) return
        synchronized(resultsLock) { mergePending(ctx, outcomes) }
    }

    private fun mergePending(ctx: Context, outcomes: List<Outcome>) {
        runCatching {
            val merged = (pendingReport(ctx) + outcomes).distinctBy { it.jobId to it.code }.takeLast(MAX_PENDING)
            val arr = JSONArray()
            merged.forEach { o ->
                arr.put(
                    JSONObject()
                        .put("ok", o.ok)
                        .put("code", o.code)
                        .put("message", o.message)
                        .put("pkg", o.pkg)
                        .put("versionCode", o.versionCode)
                        .put("versionName", o.versionName)
                        .put("jobId", o.jobId)
                )
            }
            prefs(ctx).edit().putString(KEY_PENDING, arr.toString()).commit()
        }
    }

    fun clearPending(ctx: Context) {
        runCatching { prefs(ctx).edit().remove(KEY_PENDING).commit() }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun sh(value: String): String = EvodJob.quote(value)
}
