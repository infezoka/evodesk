package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.EngineRpmCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ClusterGaugeTest {

    private val eps = 1e-4f

    @Test
    fun progressClampsAndHandlesMissing() {
        assertEquals(0.5f, ClusterGauge.progress(50.0, 0.0, 100.0)!!, eps)
        assertEquals(0f, ClusterGauge.progress(-10.0, 0.0, 100.0)!!, eps)
        assertEquals(1f, ClusterGauge.progress(250.0, 0.0, 100.0)!!, eps)
        assertNull(ClusterGauge.progress(null, 0.0, 100.0))
        assertNull(ClusterGauge.progress(Double.NaN, 0.0, 100.0))
        assertNull("пустая шкала", ClusterGauge.progress(1.0, 5.0, 5.0))
    }

    @Test
    fun progressQuantizesToSteps() {
        // 6000/12 = шаг 500 об/мин: 1240 → 1000 (2/12), 1300 → 1500 (3/12).
        assertEquals(2f / 12, ClusterGauge.progress(1240.0, 0.0, 6000.0, 12)!!, eps)
        assertEquals(3f / 12, ClusterGauge.progress(1300.0, 0.0, 6000.0, 12)!!, eps)
    }

    @Test
    fun batteryGaugeTone() {
        val ok = ClusterGauge.battery(78.0)
        assertEquals(0.78f, ok.progress!!, eps)
        assertEquals(ClusterGauge.Tone.OK, ok.tone)
        assertEquals(ClusterGauge.Tone.WARN, ClusterGauge.battery(9.0).tone)
        assertEquals(ClusterGauge.NO_DATA, ClusterGauge.battery(null))
    }

    @Test
    fun temperatureGauges() {
        val t = ClusterGauge.batteryTemp(20.0)
        assertEquals(0.5f, t.progress!!, eps) // -20..60
        assertEquals(ClusterGauge.Tone.ACCENT, t.tone)
        assertEquals(ClusterGauge.Tone.WARN, ClusterGauge.batteryTemp(50.0).tone)
        assertEquals(ClusterGauge.Tone.WARN, ClusterGauge.batteryTemp(-5.0).tone)
        assertEquals(ClusterGauge.Tone.ACCENT, ClusterGauge.coolant(90.0).tone)
        assertEquals(ClusterGauge.Tone.WARN, ClusterGauge.coolant(110.0).tone)
        assertEquals(ClusterGauge.NO_DATA, ClusterGauge.coolant(Double.NaN))
    }

    @Test
    fun rpmHasNoFalsePrecision() {
        assertEquals(ClusterGauge.NO_DATA, ClusterGauge.rpm(null))
        val off = ClusterGauge.rpm(0.0)
        assertEquals(0f, off.progress!!, eps)
        assertEquals(ClusterGauge.Tone.MUTED, off.tone)
        // 1520 и 1610 об/мин — одна и та же точка шкалы.
        assertEquals(ClusterGauge.rpm(1520.0), ClusterGauge.rpm(1610.0))
    }

    /** M8: дуга, текст и цвет карточки RPM — одно состояние engineRpm. */
    @Test
    fun rpmGaugeFollowsEngineRpmState() {
        fun g(rpm: Double?, proven: Boolean?) =
            ClusterGauge.gauge(ClusterWidget.Kind.RPM, null, null, null, rpm, proven)!!
        assertEquals(ClusterGauge.NO_DATA, g(null, true))
        assertEquals("63862 — счётчик, не обороты", ClusterGauge.NO_DATA, g(63_862.0, true))
        assertEquals("«0?»: не доказано — без дуги", ClusterGauge.NO_DATA, g(0.0, false))
        assertEquals(ClusterGauge.Gauge(0f, ClusterGauge.Tone.MUTED), g(0.0, true))
        // 350 об/мин: текст пишет число — дуга тоже «работает» (раньше пороги были разные).
        assertEquals(ClusterGauge.Tone.ACCENT, g(350.0, true).tone)
        assertEquals("350", EngineRpmCard.text(350.0, true))
        for (f in listOf("ClusterOverlayService", "ClusterCardCompose", "ClusterActivity", "ClusterEditorActivity")) {
            val src = source(f)
            assertFalse(f, src.contains(Regex("\\b(v|vehicle)\\.rpm\\b|optNum\\(\\w+, \"rpm\"\\)")))
        }
    }

    private fun source(name: String) = listOf("src/main/java", "app/src/main/java")
        .map { java.io.File(it, "com/evolute/evodeck/ui/cluster/$name.kt") }.first { it.isFile }.readText()

    @Test
    fun gaugeOnlyForScaledKinds() {
        assertNull(ClusterGauge.gauge(ClusterWidget.Kind.CLOCK, 50.0, 20.0, 80.0, 900.0))
        assertNull(ClusterGauge.gauge(ClusterWidget.Kind.SPEED, 50.0, 20.0, 80.0, 900.0))
        assertEquals(0.5f, ClusterGauge.gauge(ClusterWidget.Kind.BATTERY, 50.0, null, null, null)!!.progress!!, eps)
    }
}
