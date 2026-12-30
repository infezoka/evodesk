package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Поиск shell: чтобы тесты скриптов не пропускались молча там, где Git Bash есть. */
class PosixShellTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val git = "C:\\Program Files\\Git\\bin\\bash.exe"

    private fun find(vararg env: Pair<String, String>, windows: Boolean = true, files: List<String>) =
        PosixShell.find(mapOf(*env)::get, windows) { it in files }

    @Test
    fun gitBashIsFoundInUsualPlacesAndByPath() {
        assertEquals(listOf(git, "--posix"), find(files = listOf(git)))
        val other = "D:\\Tools\\Git"
        for (dir in listOf("cmd", "bin", "mingw64\\bin")) {
            assertEquals(
                dir, listOf("$other\\bin\\bash.exe", "--posix"),
                find("PATH" to "C:\\Windows\\System32;\"$other\\$dir\\\"", files = listOf("$other\\$dir\\git.exe", "$other\\bin\\bash.exe"))
            )
        }
        val user = "C:\\Users\\Имя Фамилия\\AppData\\Local"
        assertEquals("$user\\Programs\\Git\\bin\\bash.exe", find("LOCALAPPDATA" to user, files = listOf("$user\\Programs\\Git\\bin\\bash.exe"))!![0])
    }

    @Test
    fun wslBashIsNotGitBash() {
        assertNull(find("PATH" to "C:\\Windows\\System32", files = listOf("C:\\Windows\\System32\\bash.exe")))
    }

    @Test
    fun explicitShellWins() {
        val mine = "D:\\My Shell\\bash.exe"
        assertEquals(listOf(mine, "--posix"), find("EVODECK_SH" to "\"$mine\"", files = listOf(mine, git)))
        assertEquals(listOf("/bin/busybox", "sh"), find("EVODECK_SH" to "/bin/busybox sh", windows = false, files = listOf("/bin/busybox")))
        assertEquals("пустое — как не задано", listOf(git, "--posix"), find("EVODECK_SH" to " ", files = listOf(git)))
        assertEquals(listOf("/bin/sh"), find(windows = false, files = listOf("/bin/sh")))
    }

    @Test
    fun brokenExplicitShellFailsInsteadOfSkipping() {
        for (bad in listOf("C:\\нет\\bash.exe", "C:\\Program Files\\нет\\bash.exe")) {
            assertThrows(bad, IllegalStateException::class.java) { find("EVODECK_SH" to bad, files = listOf(git)) }
        }
    }

    @Test
    fun pathsForShell() {
        assertEquals("/c/Users/a/x.sh", PosixShell.path("C:\\Users\\a\\x.sh", gitBash = true))
        assertEquals("/tmp/x.sh", PosixShell.path("/tmp/x.sh", gitBash = false))
        assertTrue(PosixShell.plain("C:\\Users\\user"))
        assertFalse(PosixShell.plain("C:\\Users\\Имя") || PosixShell.plain("C:\\My User"))
    }

    /** Настоящий запуск: аргументы, код выхода, кириллица, кавычки и подмена команд через PATH. */
    @Test
    fun realShellRuns() {
        PosixShell.require()
        val bin = tmp.newFolder("bin")
        File(bin, "getprop").apply { writeText("#!/bin/sh\necho \"stub \$1\"\n"); setExecutable(true) }
        val f = File(tmp.root, "x.sh").apply {
            writeText("PATH=${PosixShell.path(bin)}:\$PATH\necho \"привет \$1|\$2\"\ngetprop 'a \"b\"'\ngrep -c . \"${PosixShell.path(bin)}/getprop\"\nexit 3\n")
        }
        val r = PosixShell.run(f, "a b", "c")
        assertEquals("привет a b|c\nstub a \"b\"\n2\n", r.out)
        assertEquals(3, r.code)
        assertThrows(AssertionError::class.java) { PosixShell.eval(tmp.root, "sleep 5", timeoutS = 1) }
    }
}
