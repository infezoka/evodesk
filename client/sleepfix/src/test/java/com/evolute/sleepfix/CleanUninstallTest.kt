package com.evolute.sleepfix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Требование «чистое удаление» (docs/SLEEP-FIX.md, «Отдельное приложение SleepFix»):
 * после `pm uninstall` и перезагрузки машина как на стоке. Поэтому SleepFix ничего не
 * отключает и не меняет в системе, а служебные файлы держит в одном каталоге.
 *
 * Проверка по исходникам: на JVM-тестах машина недоступна.
 */
class CleanUninstallTest {

    private fun file(path: String): File =
        listOf(File(path), File("sleepfix", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    /** Код без комментариев: в них запрещённые команды упомянуты как запрет. */
    private fun kotlinCode(): String = File("src/main/java").let { root ->
        listOf(root, File("sleepfix/src/main/java")).first { it.exists() }.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .joinToString("\n") { f ->
                f.readText()
                    .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
                    .lines().joinToString("\n") { it.substringBefore("//") }
            }
    }

    private fun commands(): List<String> = listOf(
        FstrimFix.cancelCommand(),
        FstrimFix.jobStateCommand(),
        FstrimFix.probeCommand(),
        FstrimFix.logTailCommand(),
        FstrimFix.startCommand(1L, 1L, "b", 585L, FstrimFix.LockOwner("a", 7L)),
        FstrimFix.releaseCommand(FstrimFix.LockOwner("b", null)),
        FstrimFix.verifyCommand(),
        FstrimFix.trimCommand(0L),
        FstrimFix.trimCommand(585L)
    )

    @Test
    fun `app never changes the system by itself`() {
        val forbidden = listOf(
            "pm disable", "pm enable", "pm grant", "pm revoke", "pm uninstall", "pm install",
            "settings put", "settings delete",
            "setprop", "appops", "mount -uw", "mount -o",
            "wakelock", "alarmmanager", "foregroundservice", "startservice",
            "qnxcmd", "ppm ", "deviceadmin"
        )
        val code = kotlinCode().lowercase()
        val hits = forbidden.filter { code.contains(it) }
        assertTrue("в коде есть запрещённое: $hits", hits.isEmpty())
    }

    @Test
    fun `shell commands touch only their own files and read-only system paths`() {
        val own = FstrimFix.DIR
        val readOnly = setOf(
            "/proc/sys/kernel/random/boot_id", "/proc/uptime", "/data/system/last-fstrim", "/dev/null",
            // /proc/$p/cmdline — только чтение (проверка владельца блокировки); регулярка рвёт путь на $p.
            "/proc", "/cmdline"
        )
        val paths = Regex("/(?:[A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+")
        val stray = ArrayList<String>()
        val badWrites = ArrayList<String>()
        for (cmd in commands()) {
            paths.findAll(cmd).map { it.value }.forEach { p ->
                if (p !in readOnly && p != own && !p.startsWith("$own/")) stray += "$p в: $cmd"
            }
            // Каждое перенаправление вывода — в файл или в /dev/null (2>&1 не в счёт).
            Regex(">{1,2}\\s*([^\\s;&|)]+)").findAll(cmd).forEach { m ->
                val target = m.groupValues[1]
                if (target != "/dev/null" && !target.startsWith("$own/")) badWrites += "$target в: $cmd"
            }
        }
        assertTrue("лишние пути: $stray", stray.isEmpty())
        assertTrue("запись вне $own: $badWrites", badWrites.isEmpty())
    }

    @Test
    fun `manifest asks only for the two permissions and has no services`() {
        val manifest = file("src/main/AndroidManifest.xml").readText()
        val permissions = Regex("uses-permission[^>]*android:name=\"([^\"]+)\"").findAll(manifest).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf("android.permission.INTERNET", "android.permission.RECEIVE_BOOT_COMPLETED"),
            permissions
        )
        assertFalse("служб быть не должно", manifest.contains("<service"))
        assertFalse("отдельных процессов быть не должно", manifest.contains("android:process"))
        assertTrue(manifest.contains("android:name=\".MainActivity\""))
        assertTrue(manifest.contains("android:name=\".BootReceiver\""))
        assertEquals(1, Regex("<receiver").findAll(manifest).count())
        assertEquals(1, Regex("<activity").findAll(manifest).count())
    }

    @Test
    fun `support link is the project one`() {
        val strings = file("src/main/res/values/strings.xml").readText()
        val url = Regex("name=\"thanks_url\">([^<]+)<").find(strings)?.groupValues?.get(1)
        assertEquals("https://pay.cloudtips.ru/p/de260b0a", url)
    }
}
