package com.evolute.evodeck.core.units

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Чистые конверсии и форматирование единиц: без Android и SharedPreferences. */
class UnitsTest {

    @Test
    fun parseModeFallsBackToMetric() {
        assertEquals(UnitsMode.METRIC, UnitsMode.parse(null))
        assertEquals(UnitsMode.METRIC, UnitsMode.parse(""))
        assertEquals(UnitsMode.METRIC, UnitsMode.parse("что-то"))
        assertEquals(UnitsMode.METRIC, UnitsMode.parse(" metric "))
        assertEquals(UnitsMode.IMPERIAL, UnitsMode.parse("imperial"))
        assertEquals(UnitsMode.IMPERIAL, UnitsMode.parse("IMPERIAL"))
    }

    @Test
    fun distanceConversions() {
        assertEquals(1.609344, Units.milesToKm(1.0), 1e-9)
        assertEquals(1.0, Units.kmToMiles(1.609344), 1e-9)
    }

    @Test
    fun temperatureConversions() {
        assertEquals(32.0, Units.celsiusToFahrenheit(0.0), 1e-9)
        assertEquals(212.0, Units.celsiusToFahrenheit(100.0), 1e-9)
        assertEquals(0.0, Units.fahrenheitToCelsius(32.0), 1e-9)
        assertEquals(37.0, Units.fahrenheitToCelsius(98.6), 1e-9)
    }

    @Test
    fun distanceMetricAndImperial() {
        assertEquals("12.3 км", Units.distance(12.34, UnitsMode.METRIC))
        assertEquals("0.0 км", Units.distance(0.0, UnitsMode.METRIC))
        assertEquals("912 км", Units.distance(912.0, UnitsMode.METRIC))
        assertEquals("6.2 миль", Units.distance(10.0, UnitsMode.IMPERIAL))
        assertEquals("567 миль", Units.distance(912.0, UnitsMode.IMPERIAL))
    }

    @Test
    fun distancePartsSplitsValueAndUnit() {
        val metric = Units.distanceParts(12.34, UnitsMode.METRIC)
        assertEquals("12.3", metric.value)
        assertEquals("км", metric.unit)

        val imperial = Units.distanceParts(10.0, UnitsMode.IMPERIAL)
        assertEquals("6.2", imperial.value)
        assertEquals("миль", imperial.unit)
    }

    @Test
    fun temperatureFormatting() {
        assertEquals("20.0 °C", Units.temp(20.0, UnitsMode.METRIC))
        assertEquals("68.0 °F", Units.temp(20.0, UnitsMode.IMPERIAL))
        assertEquals("32.0 °F", Units.temp(0.0, UnitsMode.IMPERIAL))
    }

    @Test
    fun consumptionFormatting() {
        assertEquals("18.0 кВт·ч/100 км", Units.consumption(18.0, UnitsMode.METRIC))
        assertEquals("3.45 миль/кВт·ч", Units.consumption(18.0, UnitsMode.IMPERIAL))
        // Нет данных: ноль и отрицательное не делим.
        assertEquals("—", Units.consumption(0.0, UnitsMode.METRIC))
        assertEquals("—", Units.consumption(0.0, UnitsMode.IMPERIAL))
        assertNull(Units.kwhPer100ToMilesPerKwh(0.0))
        assertNull(Units.kwhPer100ToMilesPerKwh(Double.NaN))
    }

    @Test
    fun speedFormatting() {
        assertEquals("100 км/ч", Units.speed(100, UnitsMode.METRIC))
        assertEquals("62 миль/ч", Units.speed(100, UnitsMode.IMPERIAL))
        assertEquals("0 миль/ч", Units.speed(0, UnitsMode.IMPERIAL))
    }
}
