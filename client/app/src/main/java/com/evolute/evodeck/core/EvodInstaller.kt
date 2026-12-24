package com.evolute.evodeck.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Collections
import java.util.Locale
import java.util.UUID

/**
 * Установка APK через короткоживущий root-процесс `EvoInstall` (evo.dex).
 * Больше не требует AdbShell в system_server: процесс использует публичный
 * PackageInstaller, а при сбое механики — `cmd package install`.
 *
 * Отдельно — [reconcile]: self-update убивает процесс EvoDeck до того, как
 * `install()` дочитает результат. JSON остаётся в /data/local/tmp/evodeck,
 * и новый процесс забирает его при следующем запуске (Dashboard/boot).
 */
object EvodInstaller {

    private const val DIR = "/data/local/tmp/evodeck"
    private const val ARCHIVE_DIR = "$DIR/evod-archive"
    private const val PREFS = "evod_reconcile"
    private const val KEY_SEEN = "seen"
    private const val KEY_PENDING = "pending"
    /** Версия схемы результата, которую понимает этот код (`v` в JSON). */
    private const val SCHEMA_VERSION = 1
    /** Результаты старше этого возраста не показываем — только архивируем. */
    private const val MAX_AGE_SEC = 3L * 24 * 60 * 60
    /** Сколько свежих файлов разбираем за один проход; более старые — в архив. */
    private const val MAX_RESULTS = 20
    private const val MAX_SEEN = 40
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

    fun install(
        ctx: Context,
        adb: Adb,
        remote: String,
        expected: InstallVerifier.ApkInfo?,
        allowDowngrade: Boolean = false,
        timeoutSec: Int = 180
    ): Outcome {
        val size = adb.shell("stat -c %s ${sh(remote)} 2>/dev/null").output.trim().toLongOrNull() ?: 0L
        if (size <= 0L) return Outcome(false, "INTEGRITY", "APK не читается на устройстве")
        if (!EvoDex.ensure(ctx, adb)) {
            return Outcome(false, "MECHANICS", "не удалось разложить evo.dex")
        }
        val id = UUID.randomUUID().toString().replace("-", "").take(16)
        activeJobs.add(id)
        try {
            val result = "$DIR/evod-$id.json"
            val out = "$DIR/evod-$id.out"
            val pkg = expected?.pkg.orEmpty()
            val vc = expected?.versionCode ?: 0L
            val sha = expected?.sha256.orEmpty()
            val allow = if (allowDowngrade) "1" else "0"
            // Состояние пакета до установки: без него на таймауте нельзя отличить
            // «поставилось» от «та же версия уже стояла» (переустановка того же vc).
            val before = expected?.let { InstallVerifier.state(adb, it.pkg) }
            val cmd = "setsid nohup env CLASSPATH=${EvoDex.DEX} app_process /system/bin EvoInstall " +
                "install ${sh(remote)} ${sh(result)} ${sh(pkg)} $vc ${sh(sha)} $allow " +
                "> ${sh(out)} 2>&1 </dev/null &"
            adb.shell("mkdir -p $DIR")
            val started = adb.shell(cmd)
            if (started.exitCode != 0) {
                return Outcome(false, "MECHANICS", "не удалось запустить evod: ${started.output.take(160)}")
            }

            val deadline = System.currentTimeMillis() + timeoutSec * 1000L
            while (System.currentTimeMillis() < deadline) {
                val raw = adb.shell("cat ${sh(result)} 2>/dev/null").output.trim()
                if (raw.startsWith("{")) {
                    val json = runCatching { JSONObject(raw) }.getOrNull()
                    if (json == null) {
                        markSeen(ctx, id, "INTERNAL")
                        archiveResult(adb, result)
                        return Outcome(false, "INTERNAL", "evod вернул не JSON", jobId = id)
                    }
                    val ok = json.optBoolean("ok", false)
                    val code = json.optString("code", if (ok) "" else "FAILED")
                    val message = json.optString("message", json.optString("statusName", ""))
                    val rpkg = json.optString("pkg", pkg)
                    val rvc = json.optLong("installedVersionCode", json.optLong("versionCode", vc))
                    if (!ok) {
                        // Результат прочитан — в архив, чтобы reconcile не показал его повторно.
                        markSeen(ctx, id, code.ifBlank { "FAILED" })
                        archiveResult(adb, result)
                        return Outcome(false, code.ifBlank { "FAILED" }, message.ifBlank { "установка не удалась" }, jobId = id)
                    }
                    // Независимая сверка по PM: evod не единственный источник истины.
                    if (rpkg.isNotBlank() && rvc > 0) {
                        val st = InstallVerifier.state(adb, rpkg)
                        if (st == null || st.versionCode != rvc) {
                            markSeen(ctx, id, "INCONSISTENT")
                            archiveResult(adb, result)
                            return Outcome(false, "INCONSISTENT", "PM не подтвердил версию $rpkg", jobId = id)
                        }
                    }
                    markSeen(ctx, id, "")
                    archiveResult(adb, result)
                    return Outcome(true, "", message, rpkg, rvc, json.optString("installedVersionName", ""), id)
                }
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                    return Outcome(false, "ABORTED", "установка прервана", jobId = id)
                }
            }

            // Результат не появился: не повторяем вслепую, сначала смотрим PM.
            if (expected != null) {
                val st = InstallVerifier.state(adb, expected.pkg)
                if (timeoutVerified(before, st, expected.versionCode)) {
                    return Outcome(true, "", "установлено (result timeout)", expected.pkg, expected.versionCode, jobId = id)
                }
            }
            return Outcome(false, "EVOD_LOST", "evod не оставил результат за ${timeoutSec}с", jobId = id)
        } finally {
            activeJobs.remove(id)
        }
    }

    /**
     * Читает оставшиеся `evod-*.json`, сверяет их с PackageManager и убирает
     * обработанные в `evod-archive/`. Возвращает только новые результаты:
     * уже показанные jobId (в т.ч. при недоступном PM) повторно не возвращаются.
     *
     * `evod-*.out` не трогаем — остаются для диагностики.
     */
    @Synchronized
    fun reconcile(ctx: Context, adb: Adb, limit: Int = MAX_RESULTS): List<Outcome> {
        val outcomes = ArrayList<Outcome>()
        val files = runCatching { listResults(adb) }.getOrDefault(emptyList())
        if (files.isEmpty()) return outcomes

        val prefs = prefs(ctx)
        val seen = (prefs.getString(KEY_SEEN, "") ?: "").lineSequence()
            .filter { it.isNotBlank() }
            .toMutableList()
        val nowSec = System.currentTimeMillis() / 1000L
        val ordered = files.sortedBy { it.mtime }

        fun remember(id: String, code: String): Boolean {
            val key = "$id|$code"
            if (key in seen) return false
            seen += key
            return true
        }

        fun report(file: ResultFile, outcome: Outcome, terminal: Boolean) {
            if (remember(file.id, outcome.code)) outcomes += outcome
            // Терминальный результат больше не нужен: даже если запись в prefs
            // потеряется, следующая установка создаст новый jobId.
            if (terminal) runCatching { archiveResult(adb, file.path) }
        }

        ordered.forEachIndexed { index, file ->
            val tooOld = file.mtime > 0 && file.mtime < nowSec - MAX_AGE_SEC
            val tooMany = ordered.size - index > limit
            if (tooOld || tooMany) {
                runCatching { archiveResult(adb, file.path) }
                return@forEachIndexed
            }
            // Результат установки, которая ещё идёт в этом процессе, не забираем.
            if (file.id in activeJobs) return@forEachIndexed

            val raw = runCatching {
                adb.shell("cat ${sh(file.path)} 2>/dev/null").output.trim()
            }.getOrDefault("")
            if (raw.isEmpty()) {
                // Пустой ответ = файл пуст/не читается ИЛИ отвалился ADB. Не архивируем
                // и не показываем ложный «повреждён»: без живого ADB просто выходим.
                val alive = runCatching {
                    adb.shell("echo ok").output.trim() == "ok"
                }.getOrDefault(false)
                if (!alive) return outcomes
                report(
                    file,
                    Outcome(false, "CORRUPT", "результат evod пуст", jobId = file.id),
                    terminal = true
                )
                return@forEachIndexed
            }
            val json = if (raw.startsWith("{")) runCatching { JSONObject(raw) }.getOrNull() else null
            if (json == null) {
                report(
                    file,
                    Outcome(false, "CORRUPT", "результат evod повреждён или не читается", jobId = file.id),
                    terminal = true
                )
                return@forEachIndexed
            }

            val (outcome, terminal) = evaluate(adb, file.id, json)
            report(file, outcome, terminal)
        }

        runCatching {
            // commit(), а не apply(): процесс может быть убит сразу после boot-приёма.
            prefs.edit().putString(KEY_SEEN, seen.takeLast(MAX_SEEN).joinToString("\n")).commit()
        }
        return outcomes
    }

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
        runCatching {
            val merged = (pendingReport(ctx) + outcomes).takeLast(MAX_PENDING)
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

    // ---------------------------------------------------------------- internals

    private data class ResultFile(val id: String, val path: String, val mtime: Long)

    private fun listResults(adb: Adb): List<ResultFile> {
        val out = adb.shell("stat -c '%Y|%n' ${sh(DIR)}/evod-*.json 2>/dev/null").output
        return out.lineSequence().mapNotNull { line ->
            val text = line.trim()
            val sep = text.indexOf('|')
            if (sep <= 0) return@mapNotNull null
            val mtime = text.substring(0, sep).toLongOrNull() ?: return@mapNotNull null
            val path = text.substring(sep + 1)
            val name = path.substringAfterLast('/')
            if (!name.startsWith("evod-") || !name.endsWith(".json")) return@mapNotNull null
            val id = name.removePrefix("evod-").removeSuffix(".json")
            if (id.isEmpty()) return@mapNotNull null
            ResultFile(id, path, mtime)
        }.toList()
    }

    /**
     * Сверка одного результата. `terminal=true` — файл можно архивировать:
     * повторно он ничего не даст (успех подтверждён PM либо отказ окончательный).
     */
    private fun evaluate(adb: Adb, id: String, json: JSONObject): Pair<Outcome, Boolean> {
        val schema = json.optInt("v", 0)
        if (schema > SCHEMA_VERSION) {
            return Outcome(
                false, "UNSUPPORTED",
                "формат результата evod v$schema новее приложения", jobId = id
            ) to true
        }
        val jobId = json.optString("jobId", "").trim()
        if (jobId.isNotEmpty() && jobId != id) {
            return Outcome(
                false, "CORRUPT",
                "jobId результата не совпадает с именем файла", jobId = id
            ) to true
        }
        if (!json.has("ok")) {
            return Outcome(false, "CORRUPT", "в результате evod нет поля ok", jobId = id) to true
        }

        val ok = json.optBoolean("ok", false)
        val pkg = json.optString("pkg", "").trim()
        val target = json.optLong("versionCode", 0L)
        val installed = json.optLong("installedVersionCode", target)
        val versionName = json.optString("installedVersionName", "").trim()
        val code = normalizeCode(json)
        val message = json.optString("message", "").trim()
            .ifBlank { json.optString("statusName", "").trim() }
            .ifBlank { if (ok) "установлено" else "установка не удалась" }

        if (ok) {
            if (pkg.isEmpty() || installed <= 0L) {
                return Outcome(
                    false, "CORRUPT",
                    "evod сообщил успех без пакета или версии", jobId = id
                ) to true
            }
            val pm = InstallVerifier.state(adb, pkg)
            if (pm == null) {
                // Не путаем «пакета нет» с «ADB отвалился»: без PM успех не подтверждаем.
                val alive = runCatching {
                    adb.shell("echo ok").output.trim() == "ok"
                }.getOrDefault(false)
                return if (alive) {
                    Outcome(
                        false, "INCONSISTENT",
                        "PM не видит $pkg после установки",
                        pkg, installed, versionName, id
                    ) to true
                } else {
                    Outcome(
                        false, "UNCONFIRMED",
                        "PM недоступен, успех evod не подтверждён",
                        pkg, installed, versionName, id
                    ) to false
                }
            }
            if (pm.versionCode < installed) {
                return Outcome(
                    false, "INCONSISTENT",
                    "PM показывает ${pm.versionCode}, evod сообщил $installed",
                    pkg, pm.versionCode, versionName, id
                ) to true
            }
            val shown = if (pm.versionCode > installed) "${pm.versionCode} (новее цели $installed)" else installed.toString()
            return Outcome(
                true, "",
                "PM подтвердил $pkg $shown",
                pkg, pm.versionCode, versionName, id
            ) to true
        }

        // evod сообщил отказ. NEEDS_USER_ACTION не окончателен: пользователь мог
        // подтвердить установку уже после смерти процесса. Если PM уже видит
        // целевую версию — это успех, иначе файл оставляем до следующей проверки.
        if (code == "NEEDS_USER_ACTION") {
            if (pkg.isNotEmpty() && installed > 0L) {
                val pm = InstallVerifier.state(adb, pkg)
                if (pm != null && pm.versionCode >= installed) {
                    return Outcome(
                        true, "",
                        "PM подтвердил $pkg ${pm.versionCode} (после подтверждения)",
                        pkg, pm.versionCode, versionName, id
                    ) to true
                }
            }
            return Outcome(
                false, code,
                "установка ждёт подтверждения на устройстве",
                pkg, installed, versionName, id
            ) to false
        }
        if (pkg.isNotEmpty() && installed > 0L) {
            val pm = InstallVerifier.state(adb, pkg)
            if (pm != null && pm.versionCode >= installed) {
                // evod мог не успеть открыть APK (файл уже удалён новым процессом после
                // self-update), но PackageManager уже показывает целевую версию — успех.
                return Outcome(
                    true, "",
                    "PM подтвердил $pkg ${pm.versionCode} (evod: $message)",
                    pkg, pm.versionCode, versionName, id
                ) to true
            }
        }
        return Outcome(false, code, message, pkg, installed, versionName, id) to true
    }

    private fun normalizeCode(json: JSONObject): String {
        val code = json.optString("code", "").trim().uppercase(Locale.US)
        val status = json.optString("statusName", "").trim().uppercase(Locale.US)
        val message = json.optString("message", "").trim().lowercase(Locale.US)
        if (code == "NEEDS_USER_ACTION" || status == "PENDING_USER_ACTION" ||
            message.contains("pending user action") || message.contains("user action")
        ) {
            return "NEEDS_USER_ACTION"
        }
        if (code.isNotEmpty()) return code
        if (status == "BLOCKED" || status == "FAILURE_BLOCKED" ||
            message.contains("blocked") ||
            (message.contains("adb") && message.contains("disabled"))
        ) {
            return "ROM_BLOCKED"
        }
        if (status.isNotEmpty() && status != "SUCCESS") return status
        return "FAILED"
    }

    private fun archiveResult(adb: Adb, path: String): Boolean = runCatching {
        val dst = "$ARCHIVE_DIR/${path.substringAfterLast('/')}"
        adb.shell("mkdir -p ${sh(ARCHIVE_DIR)}; mv -f ${sh(path)} ${sh(dst)} 2>/dev/null").exitCode == 0
    }.getOrDefault(false)

    private fun markSeen(ctx: Context, id: String, code: String) {
        runCatching {
            val prefs = prefs(ctx)
            val seen = (prefs.getString(KEY_SEEN, "") ?: "").lineSequence()
                .filter { it.isNotBlank() }
                .toMutableList()
            val key = "$id|$code"
            if (key !in seen) seen += key
            prefs.edit().putString(KEY_SEEN, seen.takeLast(MAX_SEEN).joinToString("\n")).commit()
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun sh(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
