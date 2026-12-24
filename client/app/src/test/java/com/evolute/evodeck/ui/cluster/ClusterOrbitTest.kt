package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.EngineRpmCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClusterOrbitTest {

    private val eps = 1e-4f

    @Test
    fun progressClampsAndHandlesMissing() {
        assertEquals(0.5f, ClusterOrbit.progress(50.0, 0.0, 100.0)!!, eps)
        assertEquals(0f, ClusterOrbit.progress(-10.0, 0.0, 100.0)!!, eps)
        assertEquals(1f, ClusterOrbit.progress(250.0, 0.0, 100.0)!!, eps)
        assertNull(ClusterOrbit.progress(null, 0.0, 100.0))
        assertNull(ClusterOrbit.progress(Double.NaN, 0.0, 100.0))
        assertNull("пустая шкала", ClusterOrbit.progress(1.0, 5.0, 5.0))
    }

    @Test
    fun progressQuantizesToSteps() {
        // 6000/12 = шаг 500 об/мин: 1240 → 1000 (2/12), 1300 → 1500 (3/12).
        assertEquals(2f / 12, ClusterOrbit.progress(1240.0, 0.0, 6000.0, 12)!!, eps)
        assertEquals(3f / 12, ClusterOrbit.progress(1300.0, 0.0, 6000.0, 12)!!, eps)
    }

    @Test
    fun batteryGaugeTone() {
        val ok = ClusterOrbit.battery(78.0)
        assertEquals(0.78f, ok.progress!!, eps)
        assertEquals(ClusterOrbit.Tone.OK, ok.tone)
        assertEquals(ClusterOrbit.Tone.WARN, ClusterOrbit.battery(9.0).tone)
        assertEquals(ClusterOrbit.NO_DATA, ClusterOrbit.battery(null))
    }

    @Test
    fun temperatureGauges() {
        val t = ClusterOrbit.batteryTemp(20.0)
        assertEquals(0.5f, t.progress!!, eps) // -20..60
        assertEquals(ClusterOrbit.Tone.ACCENT, t.tone)
        assertEquals(ClusterOrbit.Tone.WARN, ClusterOrbit.batteryTemp(50.0).tone)
        assertEquals(ClusterOrbit.Tone.WARN, ClusterOrbit.batteryTemp(-5.0).tone)
        assertEquals(ClusterOrbit.Tone.ACCENT, ClusterOrbit.coolant(90.0).tone)
        assertEquals(ClusterOrbit.Tone.WARN, ClusterOrbit.coolant(110.0).tone)
        assertEquals(ClusterOrbit.NO_DATA, ClusterOrbit.coolant(Double.NaN))
    }

    @Test
    fun rpmHasNoFalsePrecision() {
        assertEquals(ClusterOrbit.NO_DATA, ClusterOrbit.rpm(null))
        val off = ClusterOrbit.rpm(0.0)
        assertEquals(0f, off.progress!!, eps)
        assertEquals(ClusterOrbit.Tone.MUTED, off.tone)
        // 1520 и 1610 об/мин — одна и та же точка шкалы.
        assertEquals(ClusterOrbit.rpm(1520.0), ClusterOrbit.rpm(1610.0))
    }

    /** M8: дуга, текст и цвет карточки RPM — одно состояние engineRpm. */
    @Test
    fun rpmGaugeFollowsEngineRpmState() {
        fun g(rpm: Double?, proven: Boolean?) =
            ClusterOrbit.gauge(ClusterWidget.Kind.RPM, null, null, null, rpm, proven)!!
        assertEquals(ClusterOrbit.NO_DATA, g(null, true))
        assertEquals("63862 — счётчик, не обороты", ClusterOrbit.NO_DATA, g(63_862.0, true))
        assertEquals("«0?»: не доказано — без дуги", ClusterOrbit.NO_DATA, g(0.0, false))
        assertEquals(ClusterOrbit.Gauge(0f, ClusterOrbit.Tone.MUTED), g(0.0, true))
        // 350 об/мин: текст пишет число — дуга тоже «работает» (раньше пороги были разные).
        assertEquals(ClusterOrbit.Tone.ACCENT, g(350.0, true).tone)
        assertEquals("350", EngineRpmCard.text(350.0, true))
        for (f in listOf("ClusterOverlayService", "ClusterOrbitCompose", "ClusterActivity", "ClusterEditorActivity")) {
            val src = source(f)
            assertFalse(f, src.contains(Regex("\\b(v|vehicle)\\.rpm\\b|optNum\\(\\w+, \"rpm\"\\)")))
        }
    }

    private fun source(name: String) = listOf("src/main/java", "app/src/main/java")
        .map { java.io.File(it, "com/evolute/evodeck/ui/cluster/$name.kt") }.first { it.isFile }.readText()

    /**
     * M14: android.graphics на JVM нет, поэтому проверяется чистый цвет краски и порядок в исходнике;
     * вид — на машине (DEVICE-CHECKLIST).
     */
    @Test
    fun bodyOpaqueInBothMoonPhases() {
        for (s in ClusterSkin.ALL) {
            assertEquals(s.id, 0xFF, ClusterOrbit.bodyFill(OrbitPalette.of(s)) ushr 24)
        }
        val src = source("ClusterOrbitView")
        val moon = src.indexOf("fill.color = ClusterOrbit.withAlpha(orbitColor, 0x73)")
        val reset = src.indexOf("fill.color = ClusterOrbit.bodyFill(pal)")
        val body = src.indexOf("c.drawCircle(cx, cy, bodyR, fill)")
        assertTrue("альфа луны сбрасывается до тела", moon in 0 until reset && reset < body)
        assertFalse(src.substring(reset + 10, body).contains("fill.color"))
    }

    @Test
    fun gaugeOnlyForScaledKinds() {
        assertNull(ClusterOrbit.gauge(ClusterWidget.Kind.CLOCK, 50.0, 20.0, 80.0, 900.0))
        assertNull(ClusterOrbit.gauge(ClusterWidget.Kind.SPEED, 50.0, 20.0, 80.0, 900.0))
        assertEquals(0.5f, ClusterOrbit.gauge(ClusterWidget.Kind.BATTERY, 50.0, null, null, null)!!.progress!!, eps)
    }

    @Test
    fun stylesPerKind() {
        assertEquals(ClusterOrbit.Style.HALO, ClusterOrbit.styleFor(ClusterWidget.Kind.CLOCK))
        assertEquals(ClusterOrbit.Style.ICON, ClusterOrbit.styleFor(ClusterWidget.Kind.BATTERY))
        assertEquals(ClusterOrbit.Style.ICON, ClusterOrbit.styleFor(ClusterWidget.Kind.TEMP))
        assertEquals(ClusterOrbit.Style.ICON, ClusterOrbit.styleFor(ClusterWidget.Kind.COOLANT))
        assertEquals(ClusterOrbit.Style.ICON, ClusterOrbit.styleFor(ClusterWidget.Kind.RPM))
        assertEquals(ClusterOrbit.Style.HALO, ClusterOrbit.styleFor(ClusterWidget.Kind.FUEL))
        assertEquals(ClusterOrbit.Style.HALO, ClusterOrbit.styleFor(ClusterWidget.Kind.RANGE))
        assertNull(ClusterOrbit.styleFor(ClusterWidget.Kind.SPEED))
        assertNull(ClusterOrbit.styleFor(ClusterWidget.Kind.GEAR))
        assertNull(ClusterOrbit.styleFor(ClusterWidget.Kind.BRAKE))
    }

    @Test
    fun arcStartsAtTopAndGoesClockwise() {
        assertEquals(-90f, ClusterOrbit.endAngleDeg(0f), eps)
        assertEquals(0f, ClusterOrbit.endAngleDeg(0.25f), eps)
        assertEquals(270f, ClusterOrbit.endAngleDeg(1f), eps)
        assertEquals(360f, ClusterOrbit.sweepDeg(2f), eps)
        assertEquals(0f, ClusterOrbit.sweepDeg(-1f), eps)
    }

    @Test
    fun phaseWrapsByPeriod() {
        val p = ClusterOrbit.PERIOD_ICON_MS
        assertEquals(0f, ClusterOrbit.phase(0, p), eps)
        assertEquals(0.5f, ClusterOrbit.phase(p / 2, p), eps)
        assertEquals(0.25f, ClusterOrbit.phase(5 * p + p / 4, p), eps)
        assertEquals(0.5f, ClusterOrbit.phase(0, p, p / 2), eps)
        assertTrue(ClusterOrbit.phase(-1, p) in 0f..1f)
    }

    @Test
    fun periodsAreSlow() {
        for (s in ClusterOrbit.Style.values()) {
            val ms = ClusterOrbit.periodMs(s)
            assertTrue("$s $ms", ms in 20_000L..40_000L)
        }
    }

    @Test
    fun moonBehindOnUpperHalf() {
        assertFalse(ClusterOrbit.isBehind(0.25f))
        assertTrue(ClusterOrbit.isBehind(0.75f))
        assertFalse("статичный кадр — луна впереди", ClusterOrbit.isBehind(ClusterOrbit.STATIC_PHASE))
    }

    @Test
    fun frameIntervalNeverAbove30Fps() {
        // Большая орбита часов (r ≈ 74 px при 165x64) упирается в потолок 30 fps.
        val big = ClusterOrbit.frameIntervalMs(400f, ClusterOrbit.PERIOD_HALO_MS)
        assertEquals(ClusterOrbit.MIN_FRAME_MS, big)
        assertTrue(1000.0 / big <= 30.0)
        // Значок 74 px: r ≈ 35 px, кадр ~73 мс (~13 fps).
        val icon = ClusterOrbit.frameIntervalMs(35f, ClusterOrbit.PERIOD_ICON_MS)
        assertTrue("$icon", icon in 60L..90L)
        // Вырожденные размеры — самый редкий кадр.
        assertEquals(ClusterOrbit.MAX_FRAME_MS, ClusterOrbit.frameIntervalMs(0f, 1000))
        assertEquals(ClusterOrbit.MAX_FRAME_MS, ClusterOrbit.frameIntervalMs(1f, 100_000))
    }

    @Test
    fun orbitStaysInsideView() {
        val icon = ClusterOrbit.orbitRadiusPx(ClusterOrbit.Style.ICON, 74f, 74f)
        assertTrue(icon < 37f)
        val halo = ClusterOrbit.orbitRadiusPx(ClusterOrbit.Style.HALO, 165f, 64f)
        assertTrue(halo < 165f / 2)
    }
}
