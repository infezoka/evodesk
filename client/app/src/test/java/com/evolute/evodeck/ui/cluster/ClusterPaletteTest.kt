package com.evolute.evodeck.ui.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Палитра значков из темы приборки: «Космос» 1:1 со старыми цветами, остальные — роли темы. */
class ClusterPaletteTest {

    @Test
    fun cosmosKeepsLegacyColors() {
        assertSame(ClusterPalette.DEFAULT, ClusterPalette.of(ClusterSkin.COSMOS))
        val d = ClusterPalette.DEFAULT
        assertEquals(0xFF8EA6FF.toInt(), d.accent)
        assertEquals(0xFF62E6B0.toInt(), d.ok)
        assertEquals(0xFFFFC57A.toInt(), d.warn)
        assertEquals(0xFF8E9ABF.toInt(), d.muted)
        assertEquals(0xFF252E4E.toInt(), d.line)
        assertEquals(0xFF161D38.toInt(), d.bodyLight)
        assertEquals(0xFF0B0F1E.toInt(), d.bodyDark)
        for (t in ClusterGauge.Tone.values()) assertEquals(t.name, ClusterGauge.color(t), d.color(t))
    }

    @Test
    fun otherSkinsUseThemeRoles() {
        for (s in ClusterSkin.ALL.filter { it.id != ClusterSkin.DEFAULT_ID }) {
            val p = ClusterPalette.of(s)
            assertEquals(s.id, s.accent, p.color(ClusterGauge.Tone.ACCENT))
            assertEquals(s.id, s.ok, p.color(ClusterGauge.Tone.OK))
            assertEquals(s.id, s.warn, p.color(ClusterGauge.Tone.WARN))
            assertEquals(s.id, s.muted, p.color(ClusterGauge.Tone.MUTED))
            assertEquals(s.id, s.cardTop or 0xFF000000.toInt(), p.bodyLight)
            assertEquals(s.id, s.cardBottom or 0xFF000000.toInt(), p.bodyDark)
            for (c in listOf(p.line, p.bodyLight, p.bodyDark)) {
                assertEquals("${s.id}: непрозрачный", 0xFF, (c ushr 24) and 0xFF)
            }
            assertNotEquals(s.id, p.bodyDark, p.line)
            assertNotEquals(s.id, ClusterPalette.DEFAULT, p)
        }
    }

    @Test
    fun mixEndpoints() {
        val a = 0xFF000000.toInt()
        val b = 0xFFFFFFFF.toInt()
        assertEquals(a, ClusterGauge.mix(a, b, 0f))
        assertEquals(b, ClusterGauge.mix(a, b, 1f))
        assertEquals(0xFF808080.toInt(), ClusterGauge.mix(a, b, 0.5f))
        assertEquals("альфа входа игнорируется", a, ClusterGauge.mix(0x00000000, b, -1f))
    }

    @Test
    fun kindBaseColorsUnchangedForRemap() {
        assertEquals(ClusterSkin.BASE_ACCENT2, ClusterGauge.kindColor(ClusterWidget.Kind.ENERGY))
        assertEquals(ClusterSkin.BASE_ACCENT2, ClusterGauge.kindColor(ClusterWidget.Kind.MEDIA))
        assertEquals(ClusterSkin.BASE_COOL, ClusterGauge.kindColor(ClusterWidget.Kind.VOLTAGE))
        assertEquals(ClusterSkin.AURORA.accent2, ClusterSkin.AURORA.kindColor(ClusterWidget.Kind.ENERGY))
        assertEquals(ClusterSkin.AURORA.cool, ClusterSkin.AURORA.kindColor(ClusterWidget.Kind.CLIMATE))
    }
}
