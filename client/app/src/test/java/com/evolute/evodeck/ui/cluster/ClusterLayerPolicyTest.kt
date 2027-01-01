package com.evolute.evodeck.ui.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Слой приборки: раскладка «только медиа» и повторный старт.
 *
 * Раньше признаком «слой показан» был только список окон виджетов. У MEDIA-only
 * раскладки он пуст, поэтому повторный `start` заново вызывал `show()`,
 * `bindService()` и `watchDisplay()/watchAppOps()`, плодя слушателей.
 */
class ClusterLayerPolicyTest {

    private fun serviceSource(): String =
        listOf(
            File("src/main/java/com/evolute/evodeck/ui/cluster/ClusterOverlayService.kt"),
            File("app/src/main/java/com/evolute/evodeck/ui/cluster/ClusterOverlayService.kt")
        ).firstOrNull { it.exists() }?.readText()
            ?: error("не найден ClusterOverlayService.kt (cwd=${File(".").absolutePath})")

    @Test
    fun `media layer alone means the layer is shown`() {
        assertTrue(ClusterLayerPolicy.shown(viewCount = 3))
        assertFalse(ClusterLayerPolicy.shown(viewCount = 0))
    }

    @Test
    fun `repeat start on a media-only layout is a no-op`() {
        // MEDIA-only: окон нет, медиа-слой работает.
        assertEquals(ClusterLayerPolicy.Action.ALREADY, ClusterLayerPolicy.onStart(showing = true, reload = false))
        assertEquals(ClusterLayerPolicy.Action.RELOAD, ClusterLayerPolicy.onStart(showing = true, reload = true))
    }

    @Test
    fun `start without a layer always builds it`() {
        assertEquals(ClusterLayerPolicy.Action.SHOW, ClusterLayerPolicy.onStart(showing = false, reload = false))
        assertEquals(ClusterLayerPolicy.Action.SHOW, ClusterLayerPolicy.onStart(showing = false, reload = true))
    }

    @Test
    fun `show succeeds when only the media layer was added`() {
        assertTrue(ClusterLayerPolicy.afterShow(addedViews = 2))
        assertFalse(ClusterLayerPolicy.afterShow(addedViews = 0))
    }

    @Test
    fun `safety begin runs once per service instance across show retries`() {
        assertTrue(ClusterLayerPolicy.shouldBeginSafety(alreadyBegan = false))
        assertFalse(ClusterLayerPolicy.shouldBeginSafety(alreadyBegan = true))
        val src = serviceSource()
        assertTrue(
            src,
            src.contains("if (ClusterLayerPolicy.shouldBeginSafety(safetyBegan))")
        )
    }

    @Test
    fun `failed show removes backdrop so retry is not blocked`() {
        val src = serviceSource()
        assertTrue(
            src,
            src.contains("if (!ok) {") &&
                src.contains("views.forEach { manager.removeViewImmediate(it) }")
        )
    }

    @Test
    fun `service treats the media layer as shown and cannot register listeners twice`() {
        val src = serviceSource()
        // MEDIA-only слой не считается «неработающим».
        assertTrue(src, src.contains("ClusterLayerPolicy.shown(views.size)"))
        assertTrue(src, src.contains("ClusterLayerPolicy.afterShow(added)"))
        // Повторный start не ставит второй DisplayListener/AppOps-watcher.
        assertTrue(src, src.contains("if (displayListener != null) return"))
        assertTrue(src, src.contains("if (appOpsWatcher != null) return"))
    }

    @Test
    fun ringingCountsAsCallAndUncoversCallZone() {
        // AudioManager: NORMAL=0, RINGTONE=1, IN_CALL=2, IN_COMMUNICATION=3.
        assertFalse(ClusterLayerPolicy.inCall(0))
        assertTrue(ClusterLayerPolicy.coverCallZone(ClusterLayerPolicy.inCall(0)))
        for (mode in 1..3) {
            assertTrue("mode=$mode", ClusterLayerPolicy.inCall(mode))
            assertFalse("mode=$mode", ClusterLayerPolicy.coverCallZone(ClusterLayerPolicy.inCall(mode)))
        }
        assertFalse(ClusterLayerPolicy.inCall(-1))
    }

    /** Сторож не поднялся на загрузке: две новые попытки, потом слой закрывается. */
    @Test
    fun guardTimeoutIsRetriedTwice() {
        assertEquals(listOf(true, true, false), (1..3).map(ClusterLayerPolicy::retryGuard))
    }

    /** Остановка непривязанного сторожа роняет его процесс: startForeground он ещё не вызвал. */
    @Test
    fun guardIsNotStoppedBeforeItConnects() {
        val dir = listOf(java.io.File("src/main/java"), java.io.File("app/src/main/java")).first { it.isDirectory }
        val calls = dir.walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            Regex("""ClusterGuardService\.stop\(([^)]*)\)""").findAll(f.readText()).map { it.groupValues[1] }
        }.toList()
        assertEquals(List(4) { "this, connected" }, calls)
    }
}
