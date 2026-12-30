package com.evolute.evodeck.core

import java.util.Locale

/** Поля результата `EvoInstall`; разбор JSON — в [EvodInstaller], чтобы правила ниже проверялись JVM-тестами. */
internal data class EvodJson(
    val v: Int = 0,
    val jobId: String = "",
    /** null — поля нет. */
    val ok: Boolean? = null,
    val pkg: String = "",
    val versionCode: Long = 0L,
    val installedVersionCode: Long = 0L,
    val versionName: String = "",
    val code: String = "",
    val statusName: String = "",
    val message: String = "",
    val cmdOutput: String = ""
) {
    /** Один и тот же отказ называется одинаково и сразу после установки, и после перезапуска. */
    val failure: String
        get() {
            val c = code.trim().uppercase(Locale.US)
            val status = statusName.trim().uppercase(Locale.US)
            val m = message.trim().lowercase(Locale.US)
            return when {
                c == "NEEDS_USER_ACTION" || status == "PENDING_USER_ACTION" || m.contains("user action") -> "NEEDS_USER_ACTION"
                // `cmd package install` убит по сроку: сессия осталась у системы.
                "[timeout" in cmdOutput -> EvodPolicy.TIMEOUT
                c.isNotEmpty() -> c
                status == "BLOCKED" || status == "FAILURE_BLOCKED" || m.contains("blocked") ||
                    m.contains("adb") && m.contains("disabled") -> "ROM_BLOCKED"
                status.isNotEmpty() && status != "SUCCESS" -> status
                else -> "FAILED"
            }
        }

    fun text(default: String): String =
        message.trim().ifBlank { statusName.trim() }.ifBlank { cmdOutput.trim().takeLast(160) }.ifBlank { default }
}

/**
 * Результаты `evod-<id>.json`: разбор сразу после установки ([finish]) и забытых — при следующем запуске ([reconcile]).
 * Каждый результат показывается один раз. Запоминаем его до архивации: архив может не удаться (пропал ADB), а код отказа —
 * измениться, поэтому для окончательных хранится сам id, без кода.
 */
internal class EvodResults(
    private val shell: (String) -> ShellResult,
    private val state: (String) -> InstallVerifier.PkgState?,
    private val parse: (String) -> EvodJson?,
    private val loadSeen: () -> String,
    private val saveSeen: (String) -> Unit,
    private val nowSec: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    /** [final] — итог окончательный: файл в архив, повторно не показывать. */
    private class Judged(val outcome: EvodInstaller.Outcome, val final: Boolean)

    private class ResultFile(val id: String, val path: String, val mtime: Long)

    /**
     * Результат только что законченной установки. [replaced] — видит ли PackageManager, что пакет действительно сменился на
     * нужную версию.
     */
    fun finish(id: String, raw: String, pkg: String, vc: Long, replaced: () -> Boolean): EvodInstaller.Outcome {
        val r = judgeNow(id, raw, pkg, vc, replaced)
        // ADB пропал до сверки: файл остаётся, его заберёт reconcile.
        if (r.final) {
            remember(id)
            archive("${EvoDex.DIR}/evod-$id.json")
        }
        return r.outcome
    }

    /** Итог задания уже показан другим путём. */
    fun settle(id: String) {
        remember(id)
    }

    private fun judgeNow(id: String, raw: String, pkg: String, vc: Long, replaced: () -> Boolean): Judged {
        val j = parse(raw) ?: return Judged(fail(id, "INTERNAL", "evod вернул не JSON"), true)
        if (j.ok != true) {
            if (replaced()) return Judged(EvodInstaller.Outcome(true, "", "установлено (подтвердил PackageManager)", pkg, vc, jobId = id), true)
            return Judged(fail(id, j.failure, j.text("установка не удалась")), true)
        }
        val rpkg = j.pkg.ifBlank { pkg }
        val rvc = j.installedVersionCode.takeIf { it > 0 } ?: j.versionCode.takeIf { it > 0 } ?: vc
        // Независимая сверка по PM: evod не единственный источник истины.
        if (rpkg.isNotBlank() && rvc > 0) {
            val st = state(rpkg) ?: state(rpkg)
            if (st == null && !alive()) {
                return Judged(fail(id, EvodPolicy.ADB, "установщик сообщил об успехе, но связь с ADB пропала до проверки; итог покажется при следующем открытии"), false)
            }
            if (st == null || st.versionCode != rvc) return Judged(fail(id, "INCONSISTENT", "PM не подтвердил версию $rpkg"), true)
        }
        return Judged(EvodInstaller.Outcome(true, "", j.text(""), rpkg, rvc, j.versionName, id), true)
    }

    /**
     * Читает оставшиеся `evod-*.json`, сверяет с PackageManager и убирает обработанные в `evod-archive/`. Возвращает только
     * новые результаты. [busy] — задания, чей результат прямо сейчас читает установка. `evod-*.out` остаются для диагностики.
     */
    fun reconcile(limit: Int, busy: Set<String>): List<EvodInstaller.Outcome> {
        val out = ArrayList<EvodInstaller.Outcome>()
        val files = runCatching { list() }.getOrDefault(emptyList()).sortedBy { it.mtime }
        for ((index, f) in files.withIndex()) {
            if (f.id in busy) continue
            if (f.mtime in 1 until nowSec() - MAX_AGE_SEC || files.size - index > limit) {
                archive(f.path)
                continue
            }
            val raw = runCatching { shell("cat ${EvodJob.quote(f.path)} 2>/dev/null").output.trim() }.getOrDefault("")
            // Пусто = файл пуст ИЛИ отвалился ADB: без живого ADB не судим.
            if (raw.isEmpty() && !alive()) return out
            val r = when {
                raw.isEmpty() -> Judged(fail(f.id, "CORRUPT", "результат evod пуст"), true)
                else -> parse(raw)?.let { judgeLater(f.id, it) }
                    ?: Judged(fail(f.id, "CORRUPT", "результат evod повреждён или не читается"), true)
            }
            // Сначала запомнить: процесс могут убить сразу после архивации.
            if (remember(f.id, if (r.final) null else r.outcome.code)) out += r.outcome
            if (r.final) archive(f.path)
        }
        return out
    }

    private fun judgeLater(id: String, j: EvodJson): Judged {
        if (j.v > SCHEMA_VERSION) return Judged(fail(id, "UNSUPPORTED", "формат результата evod v${j.v} новее приложения"), true)
        if (j.jobId.isNotEmpty() && j.jobId != id) return Judged(fail(id, "CORRUPT", "jobId результата не совпадает с именем файла"), true)
        val ok = j.ok ?: return Judged(fail(id, "CORRUPT", "в результате evod нет поля ok"), true)
        val pkg = j.pkg.trim()
        val target = j.installedVersionCode.takeIf { it > 0 } ?: j.versionCode
        val message = j.text(if (ok) "установлено" else "установка не удалась")
        fun done(success: Boolean, code: String, text: String, vc: Long = target, final: Boolean = true) =
            Judged(EvodInstaller.Outcome(success, code, text, pkg, vc, j.versionName, id), final)

        val known = pkg.isNotEmpty() && target > 0L
        if (ok && !known) return Judged(fail(id, "CORRUPT", "evod сообщил успех без пакета или версии"), true)
        val pm = if (known) state(pkg) else null
        if (ok) return when {
            // Не путаем «пакета нет» с «ADB отвалился»: без PM успех не подтверждаем.
            pm == null && !alive() -> done(false, "UNCONFIRMED", "PM недоступен, успех evod не подтверждён", final = false)
            pm == null -> done(false, "INCONSISTENT", "PM не видит $pkg после установки")
            pm.versionCode < target -> done(false, "INCONSISTENT", "PM показывает ${pm.versionCode}, evod сообщил $target", pm.versionCode)
            else -> done(true, "", "PM подтвердил $pkg " + if (pm.versionCode > target) "${pm.versionCode} (новее цели $target)" else "$target", pm.versionCode)
        }
        // evod сообщил отказ, но PackageManager уже показывает целевую версию: файл удалил новый процесс после
        // самообновления, ответ запоздал или пользователь подтвердил установку позже.
        if (pm != null && pm.versionCode >= target) return done(true, "", "PM подтвердил $pkg ${pm.versionCode} (evod: $message)", pm.versionCode)
        // Подтвердить могут и после смерти процесса: файл остаётся до следующей проверки.
        if (j.failure == "NEEDS_USER_ACTION") return done(false, j.failure, "установка ждёт подтверждения на устройстве", final = false)
        return done(false, j.failure, message)
    }

    private fun fail(id: String, code: String, message: String) = EvodInstaller.Outcome(false, code, message, jobId = id)

    private fun alive(): Boolean = runCatching { shell("echo ok").output.trim() == "ok" }.getOrDefault(false)

    /** true — раньше не показывали. [code] = null — итог окончательный: этот id больше не показываем ни с каким кодом. */
    private fun remember(id: String, code: String? = null): Boolean {
        val seen = loadSeen().lineSequence().filter { it.isNotBlank() }.toMutableList()
        val key = "$id|${code ?: FINAL}"
        // «id|код» без «|*» писали и версии до 1.137.
        val shown = "$id|$FINAL" in seen || key in seen || code == null && seen.any { it.startsWith("$id|") && it.substringAfter('|') !in OPEN }
        if (key !in seen) saveSeen((seen + key).takeLast(MAX_SEEN).joinToString("\n"))
        return !shown
    }

    private fun list(): List<ResultFile> =
        shell("stat -c '%Y|%n' '${EvoDex.DIR}'/evod-*.json 2>/dev/null").output.lineSequence().mapNotNull { line ->
            val m = Regex("""^(\d+)\|(.*/evod-([^/]+)\.json)$""").find(line.trim()) ?: return@mapNotNull null
            ResultFile(m.groupValues[3], m.groupValues[2], m.groupValues[1].toLongOrNull() ?: 0L)
        }.toList()

    private fun archive(path: String) {
        runCatching { shell("mkdir -p '$ARCHIVE'; mv -f ${EvodJob.quote(path)} '$ARCHIVE/' 2>/dev/null") }
    }

    companion object {
        /** Версия схемы результата, которую понимает этот код (`v` в JSON). */
        private const val SCHEMA_VERSION = 1
        /** Результаты старше этого возраста не показываем — только архивируем. */
        private const val MAX_AGE_SEC = 3L * 24 * 60 * 60
        /** Сколько свежих файлов разбираем за один проход; более старые — в архив. */
        const val MAX_RESULTS = 20
        private const val MAX_SEEN = 40
        private const val ARCHIVE = "${EvoDex.DIR}/evod-archive"
        private const val FINAL = "*"
        /** Не окончательные: после них ещё может прийти настоящий итог. */
        private val OPEN = setOf("NEEDS_USER_ACTION", "UNCONFIRMED")
    }
}
