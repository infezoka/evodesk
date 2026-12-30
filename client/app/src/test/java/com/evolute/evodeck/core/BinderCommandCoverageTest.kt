package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Каждая binder-команда (`settings`, `cmd`, `am`, `pm`, `svc`, `appops`) в исходниках должна идти через
 * [BinderCmd] / [Adb.binderShell]: из su-домена под Enforcing голая команда зависает.
 */
class BinderCommandCoverageTest {

    /** Начало команды: в начале строки-литерала либо после разделителя shell или `timeout … N `. */
    private val command = Regex(
        "(?:\"|[;&|(!]\\s*|\\bif\\s+|timeout [^\"\\n]*?\\d\\s+)" +
            "((?:settings\\s+(?:put|get|delete|list)|cmd\\s+(?!in\\s)[a-z_]+|svc\\s+[a-z]+|appops\\s+(?:set|get|reset)|" +
            "am\\s+(?:start|force-stop|broadcast|get-|kill|stop)|pm\\s+(?:grant|revoke|list|path|install|clear|disable|enable))" +
            "[^:А-Яа-я]{0,3}[^\\n]*)"
    )

    /** Кто оборачивает команду: в той же строке или в начале того же выражения чуть выше. */
    private val wrapped = Regex("binderShell\\(|BinderCmd\\.(?:line|part|inDomain)\\(|\\bbinder\\(adb")

    /** Строители голых команд; их вызовы проверяются ниже. */
    private val builders = mapOf(
        "FstrimGuard.kt" to listOf("fun cancelCommand()", "fun jobStateCommand()"),
        "MapsRuntime.kt" to listOf("settings delete global \$SETTING", "settings put global \$SETTING", "settings delete secure \$CONFIRMATIONS", "settings put secure \$CONFIRMATIONS"),
        "BottomBar.kt" to listOf("\"am start --display")
    )

    /** Пакет perm: sh()/runBatch() идут через PermExec → BinderCmd (PermExecTest); InstallAutoGrant — через PermExec.wrap, A11yRebind — через sh() из SelfGrant. */
    private val permFiles = setOf("SelfGrant.kt", "A11yRebind.kt", "PermissionManager.kt", "InstallAutoGrant.kt")

    private val sources: List<File> by lazy {
        listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
            .walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private fun isComment(line: String) = line.trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") }

    private fun bare(name: String, lines: List<String>): List<String> = lines.mapIndexedNotNull { i, line ->
        val m = if (isComment(line)) null else command.find(line)
        when {
            m == null || Regex("^[a-z]+ [a-z-]+(?: через|:| код| \\(убит|\\)| зав| не | failed|\\s*in )").containsMatchIn(m.groupValues[1]) -> null
            lines.subList(maxOf(0, i - 2), i + 1).filterNot(::isComment).any(wrapped::containsMatchIn) -> null
            builders[name].orEmpty().any { it in line } -> null
            else -> "$name:${i + 1}: ${line.trim()}"
        }
    }

    @Test
    fun noBareBinderCommands() {
        assertTrue(sources.size > 50)
        val bad = sources.filter { it.name !in permFiles && it.name != "BinderCmd.kt" }.flatMap { bare(it.name, it.readLines()) }
        assertEquals("голые binder-команды (нужен Adb.binderShell/BinderCmd)", emptyList<String>(), bad)
    }

    /** Результат строителей голых команд не уходит в обычный shell. */
    @Test
    fun buildersAreRunThroughHelper() {
        val direct = Regex("\\bshell\\((?:MapsFullscreen\\.(?:write|confirmation)Command|BottomBar\\.(?:plainS|s)tartCommand|FstrimGuard\\.cancelCommand)")
        val bad = sources.filter { f -> direct.containsMatchIn(f.readText().replace("binderShell", "ok")) }.map { it.name }
        assertEquals(emptyList<String>(), bad)
    }

    /** Сам поиск работает: известные плохие и хорошие строки. */
    @Test
    fun detectorSelfCheck() {
        val bad = listOf(
            "adb.shell(\"settings get global x\")", "val c = \"timeout -s KILL 5 am force-stop p\"",
            "\"sleep 1; pm list packages p\"", "a.shell(\"svc wifi enable\")", "\"if ! appops get p; then\""
        )
        for (l in bad) assertEquals(l, 1, bare("X.kt", listOf(l)).size)
        val good = listOf(
            "adb.binderShell(\"settings get global x\")", "// adb.shell(\"pm path x\")",
            "\"am start: \${out}\"", "\"am start через root-ADB\"", "\"am start failed\"", "for (cmd in attempts) {", "\"\${BinderCmd.part(\"pm list packages p\")}; x\""
        )
        for (l in good) assertEquals(l, 0, bare("X.kt", listOf(l)).size)
    }
}
