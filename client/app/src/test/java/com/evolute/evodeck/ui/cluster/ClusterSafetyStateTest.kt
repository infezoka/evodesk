package com.evolute.evodeck.ui.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Блокировка слоя приборки: падения, серии ребутов, обновление APK. */
class ClusterSafetyStateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private var uptime = 40_000L
    private var boot = "bc:1"
    private var app = "100:1"

    private val s by lazy {
        ClusterSafetyState(tmp.root, { uptime }, { boot }, { app })
    }

    private fun reboot() {
        boot = "bc:" + (boot.removePrefix("bc:").toInt() + 1)
        uptime = 40_000L
    }

    /** Процесс погиб без закрытия: следующий begin() видит RUNNING. */
    private fun crash() {
        assertTrue(s.begin())
        uptime += 10_000L
    }

    @Test
    fun refusedBeginSurvivesOnDestroy() {
        crash()
        crash()
        assertFalse("два падения подряд", s.begin())
        assertEquals(2, s.crashes)
        // Сервис: stopSelf() -> onDestroy() -> endClean(began = false).
        s.endClean(began = false)
        assertEquals(2, s.crashes)
        assertTrue(s.isBlocked())
        repeat(3) {
            assertFalse("повторный запуск заблокирован", s.begin())
            s.endClean(began = false)
        }
        assertEquals("отказы не копятся как падения", 2, s.crashes)
    }

    @Test
    fun blockSurvivesRebootAndUpdate() {
        s.noteCrash()
        s.noteCrash()
        reboot()
        app = "101:2"
        assertFalse(s.begin())
    }

    @Test
    fun manualStartClearsBlock() {
        s.noteCrash()
        s.noteCrash()
        assertTrue(s.isBlocked())
        s.enableManually()
        assertFalse(s.isBlocked())
        assertTrue(s.isEnabled())
        assertTrue(s.begin())
        assertEquals(0, s.crashes)
    }

    @Test
    fun disabledFileBlocksEvenWithoutCrashes() {
        File(tmp.root, "cluster.enabled").writeText("0")
        assertTrue(s.isBlocked())
        assertFalse(s.begin())
    }

    @Test
    fun freshInstallIsNotBlocked() {
        assertFalse(s.isBlocked())
        assertTrue(s.begin())
        assertTrue(s.isSessionOpen())
    }

    @Test
    fun sessionOpenOnlyWhileRunning() {
        assertFalse(s.isSessionOpen())
        assertTrue(s.begin())
        assertTrue(s.isSessionOpen())
        s.endClean()
        assertFalse(s.isSessionOpen())
        assertTrue(s.begin())
        assertTrue(s.isSessionOpen())
        s.endCrash()
        assertFalse(s.isSessionOpen())
    }

    @Test
    fun cleanCloseResetsCrashes() {
        crash()
        assertTrue(s.begin())
        assertEquals(1, s.crashes)
        s.endClean()
        assertEquals(0, s.crashes)
        assertTrue(s.begin())
    }

    @Test
    fun twoQuickRebootsStopAutoReturn() {
        assertTrue(s.begin())
        reboot()
        assertTrue("первый ребут ещё не блокирует", s.begin())
        assertEquals(1, s.quickReboots)
        reboot()
        assertFalse(s.begin())
        assertEquals("ребут — не падение", 0, s.crashes)
        reboot()
        assertFalse("после следующего ребута тоже", s.begin())
        s.enableManually()
        assertTrue(s.begin())
    }

    @Test
    fun stableSessionBreaksRebootSeries() {
        repeat(5) {
            assertTrue(s.begin())
            s.markStable()
            reboot()
        }
        assertEquals(0, s.quickReboots)
        assertTrue(s.begin())
        reboot()
        assertTrue("одиночный быстрый ребут после стабильной работы", s.begin())
    }

    @Test
    fun rebootAfterCleanCloseIsNotCounted() {
        repeat(4) {
            assertTrue(s.begin())
            s.endClean()
            reboot()
        }
        assertEquals(0, s.quickReboots)
    }

    @Test
    fun apkUpdateOverLiveLayerIsNotCrash() {
        repeat(5) {
            assertTrue(s.begin())
            uptime += 60_000L
            // Сторож мог успеть засчитать смерть :cluster при установке.
            s.noteCrash()
            app = "100:${it + 2}"
        }
        assertTrue(s.begin())
        assertEquals(0, s.crashes)
    }

    @Test
    fun sameApkDeathIsStillCrash() {
        crash()
        assertTrue(s.begin())
        assertEquals(1, s.crashes)
    }

    @Test
    fun writeReplacesAndLeavesNoTempFiles() {
        s.write(ClusterSafetyState.BEAT, "1")
        s.write(ClusterSafetyState.BEAT, "2")
        assertEquals("2", s.read(ClusterSafetyState.BEAT))
        val left = tmp.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue("tmp не остаются: $left", left.isEmpty())
    }

    @Test
    fun parallelWritersNeverLeaveTornValue() {
        // Три процесса пишут один ключ: у каждого свой tmp, итог — одно из целых значений.
        val values = listOf("111111", "222222", "333333")
        val threads = values.map { v ->
            Thread { repeat(50) { s.write(ClusterSafetyState.BEAT, v) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(s.read(ClusterSafetyState.BEAT) in values)
    }

    @Test
    fun firstRunAfterOldVersionIsNotCrash() {
        // 1.98 оставила RUNNING без cluster.app и cluster.stable.
        File(tmp.root, "cluster.state").writeText("RUNNING")
        File(tmp.root, "cluster.started").writeText("30000")
        File(tmp.root, "cluster.boot").writeText("bc:1")
        assertTrue(s.begin())
        assertEquals(0, s.crashes)
        assertEquals(0, s.quickReboots)
    }
}
