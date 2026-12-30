package com.evolute.evodeck.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Инвариант 3 docs/CLUSTER-SAFETY.md и docs/SLEEP-FIX.md: после загрузки слой
 * приборки сам не поднимается, а фоновые циклы уважают сон ГУ.
 * Проверка по исходникам: BootReceiver не выполняется в JVM-тесте.
 */
class BootReceiverSleepTest {

    private fun src(path: String): String =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }?.readText()
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private fun code(path: String): String =
        src(path).lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")

    @Test
    fun bootDoesNotAutostartClusterLayer() {
        val boot = code("src/main/java/com/evolute/evodeck/api/BootReceiver.kt")
        assertFalse("BootReceiver не должен трогать ClusterOverlayService", boot.contains("ClusterOverlayService"))
        assertFalse(boot.contains("VehicleGateway.start"))
    }

    @Test
    fun vehicleGatewayHonoursPowerGate() {
        val vg = code("src/main/java/com/evolute/evodeck/core/VehicleGateway.kt")
        assertTrue(vg.contains("PowerGate.awake"))
        assertTrue(vg.contains("pauseForSleep"))
        assertTrue("reconnect без потолка", vg.contains("Backoff(500L, 30_000L)"))
    }

    @Test
    fun noWakeLocksInApp() {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.exists() }
        val hits = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readText().let { it.contains("newWakeLock") || it.contains("WAKE_LOCK") } }
            .map { it.name }
            .toList()
        assertTrue("wakelock в $hits", hits.isEmpty())
    }

    @Test
    fun bootKeepsBroadcastUntilBoundedWorkIsDone() {
        val boot = code("src/main/java/com/evolute/evodeck/api/BootReceiver.kt")
        val cancel = boot.indexOf("FstrimGuard.cancel(adb)")
        val grant = boot.indexOf("SelfGrant.run(ctx, adb")
        val autostart = boot.indexOf("Autostart.apply(adb, ctx, deadline)")
        val finish = boot.indexOf("finish()", autostart)
        assertTrue("отмена job 808 должна быть до SelfGrant", cancel in 1 until grant)
        // Хвост (SelfGrant, тумблеры, FITRIM, автозапуск) не должен
        // выполняться после finish(): иначе процесс могут убить до его конца.
        assertFalse("finish() не должен вызываться сразу после отмены job 808",
            boot.substring(cancel, grant).contains("finish()"))
        assertTrue("finish() должен идти после автозапуска приложений", finish > autostart)
        // Открытие экрана отдано отложенной команде машины, а не сну в потоке broadcast.
        assertTrue(boot, boot.contains("SelfLaunch.schedule("))
        assertTrue(boot, boot.contains("\"boot\","))
        assertFalse("поток BootReceiver не должен спать", boot.contains("Thread.sleep("))
        // ADB/AdbShell закрываются в finally, а не живут до смерти процесса.
        assertTrue(boot, boot.contains("adbShellRef?.close()"))
        assertTrue(boot, boot.contains("adbRef?.close()"))
    }

    @Test
    fun bootSkipsTogglesWithoutAdbAndPassesDeadline() {
        assertFalse(bootToggleRunnable(adbPresent = false, expired = false))
        assertFalse(bootToggleRunnable(adbPresent = true, expired = true))
        assertTrue(bootToggleRunnable(adbPresent = true, expired = false))
        val boot = code("src/main/java/com/evolute/evodeck/api/BootReceiver.kt")
        assertTrue(boot, boot.contains("bootToggleRunnable(adb != null, deadline.expired)"))
        assertTrue(boot, boot.contains("CapabilityExecutor.apply(ctx, f, true, deadline, CapabilityExecutor.SOURCE_BOOT)"))
    }

    @Test
    fun bootReleasesBroadcastBeforeAnrLimit() {
        assertTrue(BOOT_PENDING_MAX_MS in 1L..20_000L)
        val boot = code("src/main/java/com/evolute/evodeck/api/BootReceiver.kt")
        assertTrue(boot, boot.contains("Handler(Looper.getMainLooper())"))
        assertTrue(boot, boot.contains("handler.postDelayed(watchdog, BOOT_PENDING_MAX_MS)"))
        assertTrue(boot, boot.contains("handler.removeCallbacks(it)"))
        assertTrue(boot, boot.contains("BootLog.record(ctx, \"boot: broadcast отпущен по таймеру"))
    }

    @Test
    fun bootIsBoundedByOneDeadline() {
        val boot = code("src/main/java/com/evolute/evodeck/api/BootReceiver.kt")
        assertTrue(boot, boot.contains("Deadline.after(Deadline.BOOT_BUDGET_MS)"))
        assertTrue(boot, boot.contains("adbShell.ensureAdb(deadline)"))
        assertTrue(boot, boot.contains("deadline.expired"))
        // По истечении срока шаг пропускается с записью в boots.log, а не молча.
        assertTrue(boot, boot.contains("BootLog.record(ctx, \"boot: срок"))
    }
}
