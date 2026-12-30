package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class ApplyReplyTest {

    private fun why(out: String) = assertThrows(IOException::class.java) { ApplyReply.result("evo-x-apply.sh", out) }.message!!

    @Test
    fun `silence is a failure`() {
        for (out in listOf("", "\n", "  \r\n ")) {
            assertEquals("evo-x-apply.sh: скрипт ничего не ответил — файл на машине пуст или вызов оборван", why(out))
            assertThrows(IOException::class.java) { ApplyReply.last("evo-x-apply.sh", out) }
        }
    }

    @Test
    fun `only an explicit verdict is success`() {
        assertEquals("APPLY_OK evo-keys pid=5", ApplyReply.result("s", "шум\nAPPLY_OK evo-keys pid=5\r\n\n"))
        assertEquals("APPLY_SKIP уже", ApplyReply.result("s", "APPLY_SKIP уже"))
        assertEquals("APPLY_OK a", ApplyReply.result("s", "APPLY_OK a\nWARNING: linker"))
        assertEquals("APPLY_FAIL evo-x hook", why("APPLY_OK часть\nAPPLY_FAIL evo-x hook"))
        assertTrue(why("OK").contains("нет итога APPLY_*, последняя строка — «OK»"))
        assertTrue(why("sh: evo-common.sh[3]: LOGS: parameter not set").contains("LOGS: parameter not set"))
    }

    /** Пустой ответ нигде не должен снова стать «OK». */
    @Test
    fun `no source turns silence into ok`() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val bad = root.walk().filter { it.extension == "kt" }.filter { f ->
            f.readText().let { "?: \"OK\"" in it || "ifBlank { \"OK\" }" in it }
        }.map { it.name }.toList()
        assertEquals(emptyList<String>(), bad)
        val shell = File(root, "com/evolute/evodeck/core/AdbShell.kt").readText()
        assertTrue(shell.contains("if (res.output.isBlank()) throw IOException(ApplyReply.silent(script))"))
        assertTrue(File(root, "com/evolute/evodeck/core/Applier.kt").readText().contains("ApplyReply.result(feature.script, "))
    }
}
