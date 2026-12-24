package com.evolute.evodeck.core

import android.media.session.PlaybackState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** M12: наблюдение за плеерами (и CallResume) не зависит от главного экрана. */
class MediaMonitorOwnersTest {

    private fun src(path: String) = listOf("src/main/java", "app/src/main/java")
        .map { File(it, "com/evolute/evodeck/$path") }.first { it.isFile }.readText()

    @Test
    fun homeDisposeKeepsCallResumeTracking() {
        var o = FeedOwners().add(MediaMonitor.OWNER_LISTENER).add(MediaMonitor.OWNER_HOME)
        o = o.remove(MediaMonitor.OWNER_HOME)
        assertTrue("служба держит наблюдение после ухода экрана", o.wanted)
        assertFalse(o.remove(MediaMonitor.OWNER_LISTENER).wanted)
        // MediaMonitor на JVM не поднимается (android.*), поэтому проводку сверяем по исходникам.
        assertTrue(src("core/MediaListenerService.kt").contains("MediaMonitor.onListenerConnected(applicationContext)"))
        assertTrue(src("ui/home/HomeActivity.kt").contains("MediaMonitor.stop(MediaMonitor.OWNER_HOME)"))
        val mon = src("core/MediaMonitor.kt")
        assertTrue(mon.contains("onListenerConnected(ctx: Context) = start(ctx, OWNER_LISTENER)"))
        assertTrue(mon.contains("if (owners.wanted) return"))
    }

    /** Пауза отмечается (по ней CallResume понимает, кто играл перед звонком), простой — нет. */
    @Test
    fun playingEdgeNotesStartAndStop() {
        val e = PlayingEdge(PlaybackState.STATE_PAUSED)
        assertFalse(e.touches(PlaybackState.STATE_BUFFERING))
        assertTrue(e.touches(PlaybackState.STATE_PLAYING))
        assertTrue("момент паузы", e.touches(PlaybackState.STATE_PAUSED))
        assertFalse(e.touches(PlaybackState.STATE_PAUSED))
        assertFalse(e.touches(null))
        assertTrue(PlayingEdge(PlaybackState.STATE_PLAYING).playing)
    }
}
