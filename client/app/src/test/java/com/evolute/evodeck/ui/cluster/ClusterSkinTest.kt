package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterSkinTest {

    @Test
    fun atLeastFourSkinsWithUniqueIds() {
        val all = ClusterSkin.ALL
        assertTrue(all.size >= 4)
        val ids = all.map { it.id }
        assertEquals(ids.toString(), ids.size, ids.toSet().size)
        assertTrue(all.all { it.title.isNotBlank() })
        // id — стабильный ключ настроек: только строчные латинские.
        assertTrue(all.all { it.id.matches(Regex("[a-z]+")) })
        assertTrue(ids.containsAll(listOf("cosmos", "aurora", "sunset", "mono")))
    }

    @Test
    fun defaultIsCosmosAndFirst() {
        assertEquals("cosmos", ClusterSkin.DEFAULT_ID)
        assertEquals(ClusterSkin.COSMOS, ClusterSkin.DEFAULT)
        assertEquals(ClusterSkin.COSMOS, ClusterSkin.ALL.first())
    }

    @Test
    fun unknownIdFallsBackToCosmos() {
        assertEquals(ClusterSkin.COSMOS, ClusterSkin.byId(null))
        assertEquals(ClusterSkin.COSMOS, ClusterSkin.byId(""))
        assertEquals(ClusterSkin.COSMOS, ClusterSkin.byId("neon-2099"))
        assertEquals("cosmos", ClusterSkin.normalizeId("???"))
        // Регистр и пробелы не мешают.
        assertEquals(ClusterSkin.SUNSET, ClusterSkin.byId("  Sunset "))
        assertEquals("aurora", ClusterSkin.normalizeId("AURORA"))
        for (s in ClusterSkin.ALL) assertEquals(s, ClusterSkin.byId(s.id))
    }

    @Test
    fun cosmosKeepsOriginalPalette() {
        val c = ClusterSkin.COSMOS
        assertEquals(ClusterBackdropSpec.TOP, c.bgTop)
        assertEquals(ClusterBackdropSpec.BOTTOM, c.bgBottom)
        assertEquals(ClusterBackdropSpec.AURORA_A, c.auroraA)
        assertEquals(ClusterBackdropSpec.AURORA_B, c.auroraB)
        // Акценты карточек «Космоса» совпадают с ClusterOrbit.kindColor для всех типов.
        for (k in ClusterWidget.Kind.values()) {
            assertEquals(k.name, ClusterOrbit.kindColor(k), c.kindColor(k))
        }
        assertEquals(ClusterOrbit.COLOR_ACCENT, c.accent)
        assertEquals(ClusterOrbit.COLOR_OK, c.ok)
        assertEquals(ClusterOrbit.COLOR_WARN, c.warn)
        assertEquals(ClusterOrbit.COLOR_MUTED, c.muted)
    }

    @Test
    fun otherSkinsActuallyDiffer() {
        for (s in ClusterSkin.ALL.drop(1)) {
            assertNotEquals(s.id, ClusterSkin.COSMOS.bgTop, s.bgTop)
            assertNotEquals(s.id, ClusterSkin.COSMOS.accent, s.accent)
            assertNotEquals(s.id, ClusterSkin.COSMOS.cardTop, s.cardTop)
        }
    }

    @Test
    fun colorsAreValidArgb() {
        for (s in ClusterSkin.ALL) {
            val colors = s.colors()
            assertEquals(20, colors.size)
            // Фон, звёзды, орбиты, контур и акценты — непрозрачные.
            val opaque = listOf(
                s.bgTop, s.bgBottom, s.star, s.starDim, s.orbit, s.orbit2, s.outline,
                s.accent, s.accent2, s.ok, s.warn, s.danger, s.cool, s.muted
            )
            for (c in opaque) assertEquals("${s.id} ${Integer.toHexString(c)}", 0xFF, (c ushr 24) and 0xFF)
            // Авроры — мягкие, не перекрывают фон.
            for (c in listOf(s.auroraA, s.auroraB)) {
                val a = (c ushr 24) and 0xFF
                assertTrue("${s.id} aurora alpha $a", a in 1..0x60)
            }
            // Стекло карточки достаточно плотное для читаемости текста.
            for (c in listOf(s.cardTop, s.cardBottom)) {
                assertTrue("${s.id} card alpha", ((c ushr 24) and 0xFF) >= 0xC0)
            }
            for (c in listOf(s.panelTop, s.panelBottom)) {
                assertTrue("${s.id} panel alpha", ((c ushr 24) and 0xFF) in 0x40..0xC0)
            }
        }
    }

    @Test
    fun remapKeepsUnknownColor() {
        val odd = 0xFF123456.toInt()
        for (s in ClusterSkin.ALL) assertEquals(odd, s.remap(odd))
    }

    @Test
    fun withAlphaReplacesOnlyAlpha() {
        assertEquals(0x2E8EA6FF, ClusterSkin.withAlpha(0xFF8EA6FF.toInt(), 0x2E))
        assertEquals(0xFF8EA6FF.toInt(), ClusterSkin.withAlpha(0x008EA6FF, 0xFF))
        assertEquals(0x008EA6FF, ClusterSkin.withAlpha(0xFF8EA6FF.toInt(), -5))
    }

    @Test
    fun clusterSkinIsRealActionInCatalog() {
        val f = FeatureCatalog.features.single { it.id == "cluster_skin" }
        assertEquals(Kind.ACTION, f.kind)
        assertNotEquals(Kind.SOON, f.kind)
        assertEquals(FeatureCatalog.S_CLUSTER, f.section)
    }
}
