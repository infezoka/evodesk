package com.evolute.evodeck.core.cluster.media

import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.ui.cluster.ClusterWidget
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CoverLayerPolicyTest {

    private val media = ClusterWidget("media", Kind.MEDIA, Zone(16, 400, 384, 480))
    private val clock = ClusterWidget("clock", Kind.CLOCK, Zone(20, 20, 200, 90))

    @Test
    fun layerWidgets_neverShowsOwnMediaWidget() {
        // Карточка EvoDeck MEDIA отключена: обложку рисует штатная media.listen (хук).
        for (coverOn in listOf(true, false)) {
            for (mediaOnly in listOf(true, false)) {
                val out = CoverLayerPolicy.layerWidgets(listOf(clock, media), coverOn, mediaOnly)
                assertTrue(out.none { it.kind == Kind.MEDIA })
                assertEquals(listOf(clock), out)
            }
        }
    }

    @Test
    fun layerWidgets_keepsOtherWidgets() {
        val out = CoverLayerPolicy.layerWidgets(listOf(clock), coverOn = true, mediaOnly = false)
        assertEquals(listOf(clock), out)
    }

    @Test
    fun featureCatalog_hasCoverToggleInClusterSection() {
        // Тумблер обложки — в разделе «Приборка и экран», а не в редакторе.
        val f = com.evolute.evodeck.feature.FeatureCatalog.byId(
            com.evolute.evodeck.core.CoverBridge.FEATURE_ID
        )
        assertTrue(f != null)
        assertEquals(com.evolute.evodeck.feature.FeatureCatalog.S_CLUSTER, f!!.section)
        assertEquals(com.evolute.evodeck.feature.Kind.TOGGLE, f.kind)
        assertTrue(f.title.contains("Обложка"))
        assertTrue(
            com.evolute.evodeck.feature.FeatureCatalog.bySection(
                com.evolute.evodeck.feature.FeatureCatalog.S_CLUSTER
            ).any { it.id == com.evolute.evodeck.core.CoverBridge.FEATURE_ID }
        )
    }

    /** Обложка идёт через нативный хук штатной карточки; переключатель — в разделе «Приборка». */
    @Test
    fun coverBridge_usesStockHookScriptAndDashboardToggle() {
        fun read(rel: String): String = listOf(File("src/main/java/$rel"), File("app/src/main/java/$rel"))
            .firstOrNull { it.isFile }?.readText() ?: error("не найден $rel (cwd=${File(".").absolutePath})")
        val src = read("com/evolute/evodeck/core/CoverBridge.kt")
        assertTrue(src.contains("evo-cover-apply.sh"))
        val service = read("com/evolute/evodeck/ui/cluster/ClusterOverlayService.kt")
        assertTrue(service.contains("CoverLayerPolicy.layerWidgets(rawLayoutFrom(intent), isCoverOn(this), mediaOnly)"))
        val applier = read("com/evolute/evodeck/core/Applier.kt")
        assertTrue(applier.contains("CoverBridge.apply"))
        val catalog = read("com/evolute/evodeck/feature/FeatureCatalog.kt")
        assertTrue(catalog.contains("CoverBridge.FEATURE_ID"))
        assertTrue(catalog.contains("S_CLUSTER"))
        val editor = read("com/evolute/evodeck/ui/cluster/ClusterEditorActivity.kt")
        assertFalse(editor.contains("Обложка трека на приборке"))
        assertFalse(editor.contains("CoverBridge.apply"))
        assertFalse(editor.contains("Kind.MEDIA, ClusterWidget.Kind"))
    }
}
