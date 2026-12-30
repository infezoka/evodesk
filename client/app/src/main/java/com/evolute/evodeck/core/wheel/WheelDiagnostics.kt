package com.evolute.evodeck.core.wheel

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.provider.Settings
import com.evolute.evodeck.core.Applier

/**
 * Самопроверка цепочки кнопок руля для экрана «Кнопки руля»:
 *
 * тумблер → evo-keys-apply.sh (status-evo_keys, enabled) → агент в com.core.system.service
 * (agent.pid == pid хоста, agent.log) → сокет evodeck_keys_v1 → WheelKeyService →
 * мапинг → действие (права на запуск поверх окон, доступ к уведомлениям для медиа).
 *
 * Root-часть читается одним shell-вызовом через локальный ADB; разбор — чистая функция
 * [parse], проверяется на JVM.
 */
object WheelDiagnostics {

    const val KEYS_DIR = "/data/local/tmp/evodeck-keys"
    const val APPLY_DIR = "/data/local/tmp/evodeck/apply"
    const val AGENTS_DIR = "/data/local/tmp/evodeck/agents"
    const val HOST = "com.core.system.service"
    private const val LOG_MARK = "---log"

    /** ok: true — норма, false — разрыв цепочки, null — справка/не определено. */
    data class Check(val title: String, val ok: Boolean?, val detail: String)

    data class Report(val checks: List<Check>, val agentLog: List<String>) {
        /** Первый разрыв цепочки — что чинить в первую очередь. */
        val firstProblem: Check? get() = checks.firstOrNull { it.ok == false }
    }

    /** Снимок клиентской стороны (без root). */
    data class Local(
        val toggleOn: Boolean,
        val serviceRunning: Boolean,
        val listening: Boolean,
        val gestures: Long,
        val lastLine: String,
        val lastLineAgoMs: Long?,
        val lastError: String,
        val canDrawOverlays: Boolean?,
        val notificationAccess: Boolean?
    )

    val SHELL: String = """
        D=$KEYS_DIR; A=$APPLY_DIR
        echo "enabled=${'$'}(cat ${'$'}D/enabled 2>/dev/null)"
        echo "status=${'$'}(cat ${'$'}A/status-evo_keys 2>/dev/null)"
        echo "marker=${'$'}(cat ${'$'}D/agent.pid 2>/dev/null)"
        m=${'$'}(cat ${'$'}D/agent.pid 2>/dev/null)
        if [ -n "${'$'}m" ] && tr '\000' ' ' < /proc/${'$'}m/cmdline 2>/dev/null | grep -q 'EvoKeys run'; then
          echo "pid=${'$'}m"
        else
          echo "pid="
        fi
        echo "killed=${'$'}([ -f ${'$'}A/killed ] && echo yes || echo no)"
        echo "agentjs=${'$'}([ -s $AGENTS_DIR/evo.dex ] && echo yes || echo no)"
        echo "selinux=${'$'}(getenforce 2>/dev/null)"
        echo "aver=${'$'}(head -n 1 ${'$'}D/agent.version 2>/dev/null)"
        echo "awant=${'$'}(echo '${WheelAgentSync.AGENT_VERSION}')"
        echo "voice=${'$'}(head -n 1 ${'$'}D/voice 2>/dev/null)"
        echo "$LOG_MARK"
        tail -n 12 ${'$'}D/agent.log 2>/dev/null
    """.trimIndent()

    fun local(ctx: Context): Local {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        return Local(
            toggleOn = WheelKeyService.enabledInPrefs(app),
            serviceRunning = WheelStatus.serviceRunning,
            listening = WheelStatus.listening,
            gestures = WheelStatus.gestures,
            lastLine = WheelStatus.lastLine,
            lastLineAgoMs = WheelStatus.lastLineAt.takeIf { it > 0 }?.let { now - it },
            lastError = WheelStatus.lastError,
            canDrawOverlays = runCatching { Settings.canDrawOverlays(app) }.getOrNull(),
            notificationAccess = runCatching {
                Settings.Secure.getString(app.contentResolver, "enabled_notification_listeners")
                    ?.contains(app.packageName) == true
            }.getOrNull()
        )
    }

    /** Root-часть; null — ADB недоступен (тогда показываем только клиентскую сторону). */
    fun readRoot(ctx: Context): String? =
        runCatching { Applier.shell(ctx.applicationContext, SHELL) }.getOrNull()

    /** Проверка сокета изнутри приложения: та же дорога, что у агента. */
    fun ping(): Boolean = runCatching {
        LocalSocket().use { s ->
            s.connect(LocalSocketAddress(WheelProtocol.SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
            s.outputStream.write("PING ${System.currentTimeMillis()}\n".toByteArray())
            s.outputStream.flush()
        }
        true
    }.getOrDefault(false)

    /** [rootChecked] = false — root-часть ещё не читали (не показываем это как сбой). */
    fun parse(local: Local, root: String?, rootChecked: Boolean = true): Report {
        val checks = ArrayList<Check>()
        checks += Check(
            "Тумблер «Перехват кнопок руля»", local.toggleOn,
            if (local.toggleOn) "включён" else "выключен — Машина → Перехват кнопок руля"
        )

        val log = ArrayList<String>()
        if (!rootChecked) {
            checks += Check("Агент на ГУ", null, "не проверялся — «Проверить цепочку»")
        } else if (root == null) {
            checks += Check("Root ADB", false, "не отвечает — состояние агента не прочитать")
        } else {
            val kv = HashMap<String, String>()
            var inLog = false
            for (raw in root.lineSequence()) {
                val line = raw.trimEnd()
                if (line == LOG_MARK) { inLog = true; continue }
                if (inLog) { if (line.isNotBlank()) log += line; continue }
                val i = line.indexOf('=')
                if (i > 0) kv[line.substring(0, i).trim()] = line.substring(i + 1).trim()
            }
            val killed = kv["killed"] == "yes"
            if (killed) checks += Check("Kill-switch apply/killed", false, "стоит — скрипты ничего не делают")
            val status = kv["status"].orEmpty()
            val enabled = kv["enabled"].orEmpty()
            checks += Check(
                "Статус status-evo_keys", status == "on",
                status.ifEmpty { "нет файла — evo-keys-apply.sh ещё не запускался" }
            )
            checks += Check(
                "Флаг агента evodeck-keys/enabled", enabled == "on",
                if (enabled == "on") "on — агент перехватывает назначенные кнопки (evodeck-keys/active)"
                else "${enabled.ifEmpty { "нет" }} — агент отдаёт кнопки штатно"
            )
            checks += Check(
                "Помощник EvoKeys (evo.dex) в agents/", kv["agentjs"] == "yes",
                if (kv["agentjs"] == "yes") "есть" else "нет или пуст — включите тумблер заново, файл восстановится"
            )
            val pid = kv["pid"].orEmpty().substringBefore(' ')
            val marker = kv["marker"].orEmpty()
            val resident = pid.isNotEmpty() && marker == pid
            checks += Check(
                "Помощник EvoKeys (agent.pid = pid)", resident,
                when {
                    resident -> "pid $pid"
                    marker.isEmpty() -> "маркера нет — помощник не запускался"
                    else -> "маркер $marker ≠ pid ${pid.ifEmpty { "—" }}: процесс перезапускался, включите заново"
                }
            )
            val aver = kv["aver"].orEmpty()
            val awant = kv["awant"].orEmpty()
            if (resident && awant.isNotEmpty()) {
                val same = aver == awant
                checks += Check(
                    "Версия помощника", same,
                    if (same) awant.substringAfter('=').let { "v$it" }
                    else "в процессе ${aver.substringAfter('=', "1").ifEmpty { "1" }.let { "v$it" }}, " +
                        "на диске v${awant.substringAfter('=')} — перезапустите помощник"
                )
            }
            val installFailed = log.lastOrNull {
                it.contains("install failed") || it.contains("Java.perform failed") ||
                    it.contains("fatal ") || it.contains("connect error")
            }
            if (installFailed != null) {
                checks += Check("Запуск EvoKeys (input_policy)", false, installFailed.substringAfter(' ').take(160))
            } else if (log.any { it.contains("installed pid=") || it.contains("already installed") }) {
                checks += Check("Запуск EvoKeys (input_policy)", true, "установлен")
            }
            // Последнее нажатие из каталога: дошло ли оно до сокета. Старый агент пишет
            // «send error» строкой перед «key=», новый — «-> stock (no listener)» в ней же.
            val lastKey = log.indexOfLast { it.contains(" key=") && !it.contains("other key=") }
            if (lastKey >= 0) {
                val keyLine = log[lastKey]
                val before = log.getOrNull(lastKey - 1).orEmpty()
                val failed = keyLine.contains("no listener") || before.contains("send error")
                checks += Check(
                    "Доставка в EvoDeck (последнее нажатие)", !failed,
                    if (failed) "агент не достучался до сокета: ${before.substringAfter("send error: ", keyLine.substringAfter(' ')).take(120)}"
                    else keyLine.substringAfter(' ').take(80)
                )
            }
            kv["voice"]?.takeIf { it.isNotEmpty() }?.let {
                val stuck = "sera=on" in it && "want=off" in it
                checks += Check("Кнопка голоса (231)", if (stuck) false else null, WheelKeyService.voiceText(it))
            }
            kv["selinux"]?.takeIf { it.isNotEmpty() }?.let { checks += Check("SELinux", null, it) }
        }

        checks += Check(
            "Приёмник WheelKeyService", local.serviceRunning,
            if (local.serviceRunning) "запущен" else "не запущен"
        )
        checks += Check(
            "Сокет ${WheelProtocol.SOCKET}", local.listening,
            if (local.listening) "слушает" else local.lastError.ifEmpty { "не слушает" }
        )
        checks += Check(
            "Нажатия от агента", if (local.gestures > 0) true else null,
            if (local.gestures > 0) {
                val ago = local.lastLineAgoMs?.let { " ${it / 1000} с назад" }.orEmpty()
                "${local.gestures}, последнее$ago: ${local.lastLine}"
            } else "пока не было — нажмите кнопку на руле"
        )
        if (local.canDrawOverlays != null) {
            checks += Check(
                "Поверх окон (запуск приложений/экранов)", local.canDrawOverlays,
                if (local.canDrawOverlays) "разрешено" else "нет — из фона Android не даст открыть приложение"
            )
        }
        if (local.notificationAccess != null) {
            checks += Check(
                "Доступ к уведомлениям (сессия Я.Музыки)", if (local.notificationAccess) true else null,
                if (local.notificationAccess) "есть" else "нет — медиа пойдёт через MediaStarter/системный ключ"
            )
        }
        return Report(checks, log)
    }
}
