package com.evolute.fogbrake.power

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * docs/SLEEP-FIX.md: FogBrake не держит wakelock, служба подписана на сон ГУ,
 * сон останавливает мост как «перезапуск» (долг по свету сохраняется), а
 * реконнект идёт с потолком. Проверка по исходникам: Android-часть в JVM не запустить.
 */
class SleepWiringTest {

    private val root: File =
        listOf(File("src/main/java"), File("fogbrake/src/main/java")).firstOrNull { it.exists() }
            ?: error("не найден src/main/java (cwd=${File(".").absolutePath})")

    private fun code(rel: String): String =
        File(root, rel).readText().lineSequence().map { it.substringBefore("//") }.joinToString("\n")

    @Test
    fun noWakeLocks() {
        val hits = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readText().let { it.contains("newWakeLock") || it.contains("WAKE_LOCK") } }
            .map { it.name }
            .toList()
        assertTrue("wakelock в $hits", hits.isEmpty())
    }

    @Test
    fun serviceFollowsPowerWatch() {
        val svc = code("com/evolute/fogbrake/FogBrakeService.kt")
        assertTrue(svc.contains("PowerWatch.init"))
        assertTrue(svc.contains("FogBrakeEngine.sleep()"))
        assertTrue(svc.contains("FogBrakeEngine.wake("))
    }

    @Test
    fun sleepKeepsBeamDebtAndReconnectIsCapped() {
        val eng = code("com/evolute/fogbrake/FogBrakeEngine.kt")
        val sleep = eng.substringAfter("fun sleep()").substringBefore("fun wake(")
        assertTrue("сон = перезапуск, а не выключение", sleep.contains("stopInternal(turnOff = false)"))
        assertFalse(sleep.contains("turnOff = true"))
        assertTrue(eng.contains("Backoff(2_000L, 60_000L)"))
        assertTrue("старт в сне должен откладываться", eng.contains("PowerWatch.awake.value"))
    }
}
