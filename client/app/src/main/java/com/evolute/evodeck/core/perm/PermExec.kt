package com.evolute.evodeck.core.perm

import com.evolute.evodeck.core.BinderCmd
import com.evolute.evodeck.core.perm.PermissionManager.State

/**
 * Чистая логика выполнения команд выдачи на F515 (docs/PERMISSIONS.md):
 * таймауты, классификация результата, пакетный скрипт, разбор `appops.xml`,
 * итоговый вердикт по факту. Без Android SDK — покрыто тестами.
 *
 * На F515 `pm grant`, `appops get|set`, `settings`, `cmd …`, `am …` могут висеть
 * минутами, хотя изменение применяется (проверено 20.12.2026, docs/ADB-RECOVERY.md).
 * `dumpsys package` и `cat /data/system/appops.xml` — быстрые.
 */
internal object PermExec {

    /** Таймаут одной изменяющей команды, секунды. */
    const val CMD_TIMEOUT_S = 8

    /** Таймаут чтения (`dumpsys`, `cat`), секунды. */
    const val READ_TIMEOUT_S = 10

    /** Общий бюджет выдачи на один пакет: дальше — «время вышло», без зависания. */
    const val TOTAL_BUDGET_MS = 60_000L

    enum class Outcome { OK, TIMEOUT, ERROR }

    /** Пакет и имена разрешений/ops вставляются в shell без кавычек — только безопасные символы. */
    private val SAFE = Regex("""^[A-Za-z0-9_.]+$""")

    fun safeToken(s: String): Boolean = SAFE.matches(s)

    /**
     * Команда со сроком; binder-команды — из домена shell ([BinderCmd]), чтение root-файлов
     * (`cat /data/system/...`) и `dumpsys` — без смены домена.
     */
    fun wrap(cmd: String, sec: Int = CMD_TIMEOUT_S): String = BinderCmd.line(cmd, sec)

    fun isTimeout(rc: Int): Boolean = BinderCmd.isTimeout(rc)

    private val ERROR_MARKERS = listOf(
        "exception", "error", "unknown", "not a changeable", "has not requested",
        "cannot grant", "not found", "failure", "no such"
    )

    fun classify(rc: Int, out: String): Outcome {
        if (isTimeout(rc)) return Outcome.TIMEOUT
        val t = out.lowercase()
        if (rc != 0 || ERROR_MARKERS.any { t.contains(it) }) return Outcome.ERROR
        return Outcome.OK
    }

    /** Понятная причина для отчёта/журнала. */
    fun reason(outcome: Outcome, out: String): String {
        if (outcome == Outcome.TIMEOUT) return "команда зависла (>$CMD_TIMEOUT_S с) и убита"
        if (outcome == Outcome.OK) return ""
        val t = out.lowercase()
        return when {
            t.contains("not a changeable permission type") -> "не runtime-разрешение — pm grant не выдаёт"
            t.contains("has not requested") -> "приложение не запрашивает это разрешение"
            t.contains("system fixed") || t.contains("policy fixed") || t.contains("fixed permission") ->
                "системное (fixed) разрешение — менять нельзя"
            t.contains("unknown package") || t.contains("package not found") -> "пакет не найден"
            t.contains("securityexception") -> "запрещено системой: ${firstLine(out)}"
            else -> firstLine(out)
        }
    }

    fun firstLine(out: String): String =
        out.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(160) ?: "exit != 0"

    // ------------------------------------------------------------ пакетный запуск

    const val MARK = "__EVO_R"

    /**
     * Скрипт, запускающий команды параллельно, каждая под отдельным `timeout`.
     * Волна длится не дольше [sec] с, сколько бы команд ни зависло.
     * Результат — строки `__EVO_R <i> <rc> <вывод в одну строку>` (см. [parseBatch]).
     */
    fun batchScript(cmds: List<String>, sec: Int = CMD_TIMEOUT_S): String = buildString {
        // Одна строка: `sh -c` через adbd, без зависимости от переводов строк.
        append("set -f; ")
        if (cmds.any(BinderCmd::isBinder)) append(BinderCmd.PROBE)
        cmds.forEachIndexed { i, c ->
            append("( o=\$(${BinderCmd.part(c, sec)} 2>&1); r=\$?; echo \"$MARK $i \$r\" \$o ) & ")
        }
        append("wait")
    }

    /** Индекс -> (rc, вывод). Отсутствующий индекс — нет ответа (считать ошибкой). */
    fun parseBatch(out: String): Map<Int, Pair<Int, String>> {
        val res = HashMap<Int, Pair<Int, String>>()
        val re = Regex("""^$MARK (\d+) (-?\d+)\s?(.*)$""")
        for (line in out.lineSequence()) {
            val m = re.find(line.trim()) ?: continue
            val i = m.groupValues[1].toIntOrNull() ?: continue
            val rc = m.groupValues[2].toIntOrNull() ?: continue
            res[i] = rc to m.groupValues[3].trim()
        }
        return res
    }

    // ------------------------------------------------------------------ вердикт

    data class Verdict(val state: State, val detail: String, val already: Boolean = false)

    /**
     * Итог одного пункта.
     * @param already было выдано до нас — команду не запускали
     * @param outcome результат команды (null — команду не запускали: нет времени)
     * @param after фактическое состояние после (null — прочитать не удалось)
     */
    fun verdict(already: Boolean, outcome: Outcome?, out: String, after: State?): Verdict {
        if (already) return Verdict(State.GRANTED, "уже было выдано", already = true)
        if (outcome == null) {
            return if (after == State.GRANTED) Verdict(State.GRANTED, "")
            else Verdict(State.UNKNOWN, "не выполнено: время вышло")
        }
        return when (after) {
            State.GRANTED -> Verdict(
                State.GRANTED,
                if (outcome == Outcome.OK) "" else "применено (проверено по состоянию; команда: ${reason(outcome, out)})"
            )
            State.DENIED -> Verdict(
                State.DENIED,
                if (outcome == Outcome.OK) "команда прошла, но состояние не изменилось" else reason(outcome, out)
            )
            else -> when (outcome) {
                // Состояние не прочитано, но команда честно завершилась успехом.
                Outcome.OK -> Verdict(State.GRANTED, "по коду возврата (состояние не прочитано)")
                Outcome.TIMEOUT -> Verdict(State.UNKNOWN, "не подтверждено: ${reason(outcome, out)}")
                Outcome.ERROR -> Verdict(State.DENIED, reason(outcome, out))
            }
        }
    }

    // -------------------------------------------------------------- appops.xml

    /** Номера ops в `appops.xml` (AOSP AppOpsManager, Android 11). */
    val OP_NUMBERS: Map<String, Int> = mapOf(
        "WRITE_SETTINGS" to 23,
        "SYSTEM_ALERT_WINDOW" to 24,
        "GET_USAGE_STATS" to 43,
        "REQUEST_INSTALL_PACKAGES" to 66,
        "MANAGE_EXTERNAL_STORAGE" to 92
    )

    /** Код режима AppOpsManager -> имя, как печатает `appops get`. */
    fun modeName(m: Int): String = when (m) {
        0 -> "allow"
        1 -> "ignore"
        2 -> "deny"
        3 -> "default"
        4 -> "foreground"
        else -> "default"
    }

    private val OP_TAG = Regex("""<op\s+n="(\d+)"([^>]*)>""")
    private val M_ATTR = Regex("""\bm="(\d+)"""")

    private fun opsIn(block: String): Map<Int, String> {
        val res = HashMap<Int, String>()
        for (m in OP_TAG.findAll(block)) {
            val n = m.groupValues[1].toIntOrNull() ?: continue
            // Нет атрибута m — режим по умолчанию для op (для спец-доступов это default).
            val mode = M_ATTR.find(m.groupValues[2])?.groupValues?.get(1)?.toIntOrNull()
            res[n] = if (mode == null) "default" else modeName(mode)
        }
        return res
    }

    /**
     * Режимы [ops] пакета из текстового `appops.xml` (Android 11).
     * uid-режим (верхний `<uid n="UID">`, ставится `appops set --uid`) важнее package-режима.
     * Отсутствующий op — `default`. null — файл не текстовый/не прочитан.
     *
     * ВНИМАНИЕ: AppOpsService пишет файл с задержкой (package ~10 с, uid до 30 мин),
     * поэтому для проверки сразу после `appops set` XML годится только как подтверждение allow.
     */
    fun appOpModesFromXml(xml: String, pkg: String, uid: Int?, ops: Collection<String>): Map<String, String>? {
        // Без закрывающего тега файл обрезан (cat убит по сроку): отсутствие op в нём ничего не значит.
        if (!xml.contains("<app-ops") || !xml.contains("</app-ops>")) return null
        val pkgModes = HashMap<Int, String>()
        val uidModes = HashMap<Int, String>()

        // package-режимы: все блоки <pkg n="pkg">…</pkg>; внутри — <uid n="UID" …> нужного uid.
        var from = 0
        val pkgOpen = "<pkg n=\"$pkg\">"
        while (true) {
            val s = xml.indexOf(pkgOpen, from)
            if (s < 0) break
            val e = xml.indexOf("</pkg>", s).let { if (it < 0) xml.length else it }
            val block = xml.substring(s, e)
            val part = if (uid != null) uidSubBlock(block, uid) else block
            if (part != null) pkgModes.putAll(opsIn(part))
            from = e
        }

        // uid-режимы: <uid n="UID"> вне <pkg>.
        if (uid != null) {
            val open = "<uid n=\"$uid\">"
            var i = xml.indexOf(open)
            while (i >= 0) {
                val lastPkgOpen = xml.lastIndexOf("<pkg ", i)
                val lastPkgClose = xml.lastIndexOf("</pkg>", i)
                if (lastPkgOpen < 0 || lastPkgClose > lastPkgOpen) {
                    val e = xml.indexOf("</uid>", i).let { if (it < 0) xml.length else it }
                    uidModes.putAll(opsIn(xml.substring(i, e)))
                }
                i = xml.indexOf(open, i + open.length)
            }
        }

        val res = LinkedHashMap<String, String>()
        for (op in ops) {
            val n = OP_NUMBERS[op] ?: continue
            res[op] = uidModes[n] ?: pkgModes[n] ?: "default"
        }
        return res
    }

    private fun uidSubBlock(pkgBlock: String, uid: Int): String? {
        val m = Regex("""<uid\s+n="$uid"[\s>]""").find(pkgBlock) ?: return null
        val e = pkgBlock.indexOf("</uid>", m.range.first).let { if (it < 0) pkgBlock.length else it }
        return pkgBlock.substring(m.range.first, e)
    }

    // ----------------------------------------------------------- dumpsys package

    private val APP_ID = Regex("""^\s*(?:userId|appId)=(\d+)""", RegexOption.MULTILINE)

    /** `userId=10123` из `dumpsys package <pkg>` -> uid для пользователя [user]. */
    fun parseUid(dump: String, user: Int): Int? {
        val appId = APP_ID.find(dump)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return user * 100_000 + appId % 100_000
    }

    /**
     * Runtime-разрешения [user] с флагами SYSTEM_FIXED/POLICY_FIXED: `pm grant` их не меняет
     * (SecurityException), выдавать бессмысленно.
     */
    fun parseFixed(dump: String, user: Int): Set<String> {
        val res = LinkedHashSet<String>()
        var currentUser = -1
        var inRuntime = false
        val header = Regex("""^User\s+(\d+):""")
        val line = Regex("""^([\w.]+):\s*granted=(true|false)(.*)$""")
        for (raw in dump.lineSequence()) {
            val t = raw.trim()
            val u = header.find(t)
            if (u != null) {
                currentUser = u.groupValues[1].toIntOrNull() ?: -1
                inRuntime = false
                continue
            }
            if (t == "runtime permissions:") {
                inRuntime = currentUser == -1 || currentUser == user
                continue
            }
            if (!inRuntime) continue
            val m = line.find(t)
            if (m != null) {
                val flags = m.groupValues[3]
                if (flags.contains("SYSTEM_FIXED") || flags.contains("POLICY_FIXED")) res += m.groupValues[1]
                continue
            }
            if (t.endsWith(":")) inRuntime = false
        }
        return res
    }

    /**
     * Доступ к окнам появился только что. Приложение, у которого до этого не вышло открыть экран
     * доступа, оставило свой тумблер выключенным — само оно его не включит.
     */
    fun overlayHint(r: PermissionManager.Report): String? =
        if (r.items.any { it.key == "SYSTEM_ALERT_WINDOW" && it.state == State.GRANTED && !it.already }) {
            "Окна поверх других разрешены. Если виджет приложения не появился, включите его в настройках " +
                "самого приложения ещё раз."
        } else null

    /** Строка в журнал: «Разрешения <pkg>: выдано N, уже M, ошибок K[, не подтверждено U]». */
    fun journalLine(action: String, r: PermissionManager.Report): String = buildString {
        append("Разрешения ").append(r.pkg)
        if (action.isNotEmpty()) append(" (").append(action).append(')')
        append(": выдано ").append(r.granted)
        append(", уже ").append(r.already)
        append(", ошибок ").append(r.failures)
        if (r.unconfirmed > 0) append(", не подтверждено ").append(r.unconfirmed)
    }
}
