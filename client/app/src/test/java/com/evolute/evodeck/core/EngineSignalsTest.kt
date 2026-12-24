package com.evolute.evodeck.core

import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.layout.ZoneValidator
import com.evolute.evodeck.ui.cluster.ClusterLayoutStore
import com.evolute.evodeck.ui.cluster.ClusterWidget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineSignalsTest {

    @Test
    fun signalMapRoundTrip() {
        val m = EngineSignals.SignalMap("0x214001a4", "0x21400174")
        assertEquals(m, EngineSignals.decode(EngineSignals.encode(m)))
    }

    @Test
    fun defaultsAndSanitize() {
        val d = EngineSignals.decode(null)
        assertEquals("0x2140019c", d.rpmId)
        assertEquals("0x21400174", d.coolantId)
        // Чужие/перепутанные ID не принимаются.
        val bad = EngineSignals.sanitize("0x21400174", "0x214003b9")
        assertEquals(EngineSignals.DEFAULT_RPM, bad.rpmId)
        assertEquals(EngineSignals.DEFAULT_COOLANT, bad.coolantId)
        assertEquals("0x2140019d", EngineSignals.sanitize("0x2140019D", null).rpmId)
    }

    @Test
    fun allCandidatesWatched() {
        val ids = EngineSignals.ALL_IDS
        listOf(
            "0x2140019c", "0x2140019d", "0x214001a4", "0x214001a5",
            "0x21400174", "0x21600102"
        ).forEach { assertTrue(it, it in ids) }
    }

    private val line = "EVOCAR_T t=1700000000000 0x2140019c=1693 0x2140019d=1707 " +
        "0x214001a4=0 0x21400174=25 0x214003ba=32 0x21600102=14.3"

    @Test
    fun rpmAndCoolantFromSelectedIds() {
        val def = VehicleGateway.parseLine(line)
        assertEquals(1693.0, def.rpm!!, 1e-9)
        assertEquals(25.0, def.coolant!!, 1e-9)
        assertEquals(true, def.engineOn)
        assertEquals(14.3, def.raw["0x21600102"]!!, 1e-9)

        val alt = VehicleGateway.parseLine(line, EngineSignals.SignalMap("0x214001a4"))
        assertEquals(0.0, alt.rpm!!, 1e-9)
        assertEquals(false, alt.engineOn)
        assertEquals(25.0, alt.coolant!!, 1e-9)
    }

    @Test
    fun missingSignalsStayNull() {
        val s = VehicleGateway.parseLine("EVOCAR_T t=1 0x214028c2=10")
        assertNull(s.rpm)
        assertNull(s.coolant)
        assertNull(s.engineOn)
        assertEquals("—", EngineSignals.formatRpm(s.rpm))
        assertEquals("-", EngineSignals.formatCoolant(s.coolant))
    }

    @Test
    fun withSignalsReappliesSelection() {
        val s = VehicleGateway.parseLine(line)
        val re = VehicleGateway.withSignals(s, EngineSignals.SignalMap("0x2140019d"))
        assertEquals(1707.0, re.rpm!!, 1e-9)
        assertEquals(25.0, re.coolant!!, 1e-9)
        assertEquals("0x2140019d", re.rpmId)
    }

    @Test
    fun engineOnThreshold() {
        assertNull(EngineSignals.engineOn(null))
        assertFalse(EngineSignals.engineOn(0.0)!!)
        assertFalse(EngineSignals.engineOn(EngineSignals.ENGINE_ON_RPM)!!)
        assertTrue(EngineSignals.engineOn(EngineSignals.ENGINE_ON_RPM + 1)!!)
        assertEquals("ДВС выкл", EngineSignals.formatRpm(0.0, verified = true))
        assertEquals("ДВС выкл", EngineSignals.formatRpm(350.0, verified = true))
        assertTrue(EngineSignals.formatRpm(1200.0, verified = true).endsWith("об/мин"))
        assertTrue(EngineSignals.formatCoolant(88.0, verified = true).endsWith("°C"))
        // До подтверждения настоящего ID карточка не показывает счётчик.
        assertEquals("—", EngineSignals.formatRpm(1200.0))
        // Масштаб ОЖ подтверждён: карточка показывает градусы.
        assertEquals("88°C", EngineSignals.formatCoolant(88.0))
        assertEquals("—", EngineSignals.formatCoolant(88.0, verified = false))
    }

    @Test
    fun defaultClusterLayoutUnchangedAndValid() {
        val d = ClusterLayoutStore.defaults
        // Раскладка под режим карты: 6 карточек по бокам, ДВС и энергия на месте.
        // Обложку трека рисует штатная карточка media.listen (хук), карточки MEDIA нет.
        assertEquals(
            listOf("power", "battery", "energy", "rpm", "doors", "brake"),
            d.map { it.id }
        )
        assertTrue(d.any { it.kind == ClusterWidget.Kind.RPM })
        assertFalse(d.any { it.kind == ClusterWidget.Kind.COOLANT })
        val r = ZoneValidator.validate(LayoutSpec.CLUSTER, d.map { it.placement() })
        assertTrue(r.violations.toString(), r.ok)
    }

    @Test
    fun newKindsParse() {
        assertEquals(ClusterWidget.Kind.RPM, ClusterWidget.Kind.parse("RPM"))
        assertEquals(ClusterWidget.Kind.COOLANT, ClusterWidget.Kind.parse("COOLANT"))
    }
}
