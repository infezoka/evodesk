package com.evolute.evodeck.core

/**
 * Единственное место, где собираются shell-команды с binder к system_server (`settings`, `cmd`,
 * `am`, `pm`, `svc`, `appops`). Чистые функции, JVM-тесты; голые команды мимо него ловит
 * `BinderCommandCoverageTest`.
 *
 * * Домен. Из root-домена `su` под Enforcing такие команды зависают, поэтому при uid 0 они идут
 *   через `runcon u:r:shell:s0`. Нужен ли и работает ли runcon, решает [PROBE] на машине одной
 *   пробой ДО команды: при uid 2000 домен и так shell, а при отказе runcon команда выполняется без
 *   него. Повтор самой команды после отказа не годится — `pm grant`/`am start` могли уже пройти.
 * * Срок. `am`/`pm`/`settings`/`appops` на Android 11 — sh-обёртки над `cmd <служба>`: KILL от
 *   `timeout` доставался обёртке, а `cmd` жил дальше и держал pipe adb. Зовём `cmd` напрямую.
 */
object BinderCmd {

    const val DOMAIN = "u:r:shell:s0"

    /** Таймаут одной команды по умолчанию, секунды. */
    const val TIMEOUT_S = 8

    /** Префикс домена, вычисленный [PROBE] (пусто — без runcon). Без одинарных кавычек: годится внутри `sh -c '…'`. */
    private const val PREFIX = "\$_b"

    const val PROBE = "_b=; [ \"\$(id -u 2>/dev/null)\" = 0 ] && runcon $DOMAIN true >/dev/null 2>&1 && " +
        "_b=\"runcon $DOMAIN\"; "

    /** Обёртка → служба `cmd`; `svc` — app_process, остаётся собой. */
    private val SERVICES = mapOf(
        "am" to "cmd activity", "pm" to "cmd package",
        "settings" to "cmd settings", "appops" to "cmd appops",
        "cmd" to "cmd", "svc" to "svc"
    )

    fun isBinder(cmd: String): Boolean = cmd.trimStart().substringBefore(' ') in SERVICES

    /** Команда в нужном домене; работает только после [PROBE] в том же shell. Не binder — без изменений. */
    fun inDomain(cmd: String): String {
        val t = cmd.trimStart()
        val service = SERVICES[t.substringBefore(' ')] ?: return cmd
        return "$PREFIX $service ${t.substringAfter(' ', "")}".trimEnd()
    }

    /** Часть составного скрипта, в начале которого стоит [PROBE]. */
    fun part(cmd: String, sec: Int = TIMEOUT_S): String = "timeout -s KILL $sec ${inDomain(cmd)}"

    /** Самостоятельная строка: проба домена (для binder-команд), срок, stderr вместе с выводом. */
    fun line(cmd: String, sec: Int = TIMEOUT_S): String =
        (if (isBinder(cmd)) PROBE else "") + part(cmd, sec) + " 2>&1"

    /** toybox/GNU timeout: 124 — таймаут, 137 — убит KILL, 143 — TERM. */
    fun isTimeout(rc: Int): Boolean = rc == 124 || rc == 137 || rc == 143
}
