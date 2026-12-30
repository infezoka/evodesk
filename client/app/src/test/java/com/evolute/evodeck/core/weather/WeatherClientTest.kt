package com.evolute.evodeck.core.weather

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистые части [WeatherClient]: разбор реального ответа Open-Meteo, расшифровка
 * WMO-кода и адрес запроса. Сеть не нужна.
 */
class WeatherClientTest {

    /** Реальный ответ `/v1/forecast` для Москвы, сокращённый до нужных полей. */
    private val sample = """
        {
          "latitude": 55.75,
          "longitude": 37.625,
          "generationtime_ms": 0.06103515625,
          "utc_offset_seconds": 10800,
          "timezone": "Europe/Moscow",
          "timezone_abbreviation": "MSK",
          "elevation": 150.0,
          "current_units": {
            "time": "iso8601",
            "interval": "seconds",
            "temperature_2m": "°C",
            "apparent_temperature": "°C",
            "weather_code": "wmo code",
            "wind_speed_10m": "km/h"
          },
          "current": {
            "time": "2026-12-09T12:30",
            "interval": 900,
            "temperature_2m": -4.2,
            "apparent_temperature": -8.1,
            "weather_code": 71,
            "wind_speed_10m": 11.5
          }
        }
    """.trimIndent()

    @Test
    fun parsesRealOpenMeteoResponse() {
        val s = WeatherClient.parse(sample, at = 1_765_000_000_000L)
        assertTrue(s != null)
        s!!
        assertEquals(-4.2, s.tempC!!, 1e-9)
        assertEquals(-8.1, s.feelsC!!, 1e-9)
        assertEquals(11.5, s.windKmh!!, 1e-9)
        assertEquals(71, s.code)
        assertEquals(1_765_000_000_000L, s.updatedAt)
        assertNull(s.error)
    }

    @Test
    fun brokenJsonGivesNull() {
        assertNull(WeatherClient.parse(""))
        assertNull(WeatherClient.parse("<html>captive portal</html>"))
        assertNull(WeatherClient.parse("""{"error":true,"reason":"bad request"}"""))
        // Блок current есть, но без температуры — показывать нечего.
        assertNull(WeatherClient.parse("""{"current":{"weather_code":3}}"""))
    }

    @Test
    fun windAndFeelsMayBeMissing() {
        val s = WeatherClient.parse("""{"current":{"temperature_2m":7.5,"weather_code":2}}""")
        assertEquals(7.5, s!!.tempC!!, 1e-9)
        assertNull(s.feelsC)
        assertNull(s.windKmh)
        assertEquals(2, s.code)
    }

    @Test
    fun describeCoversWmoGroups() {
        assertTrue(WeatherClient.describe(0).text.contains("Ясно"))
        assertTrue(WeatherClient.describe(2).text.contains("облач"))
        assertTrue(WeatherClient.describe(3).text.contains("Пасмур"))
        assertTrue(WeatherClient.describe(45).text.contains("Туман"))
        assertTrue(WeatherClient.describe(61).text.contains("Дождь"))
        assertTrue(WeatherClient.describe(71).text.contains("Снег"))
        assertTrue(WeatherClient.describe(95).text.contains("Гроза"))
        assertEquals("❄", WeatherClient.describe(73).icon)
        assertEquals("⚡", WeatherClient.describe(96).icon)
        assertEquals("нет данных", WeatherClient.describe(null).text)
        assertTrue(WeatherClient.describe(1234).text.isNotBlank())
    }

    @Test
    fun urlHasCoordinatesAndCurrentFields() {
        val u = WeatherClient.url(55.75, 37.62)
        assertEquals(
            "https://api.open-meteo.com/v1/forecast?latitude=55.7500&longitude=37.6200" +
                "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m&timezone=auto",
            u
        )
    }

    @Test
    fun ageTextIsHumanReadable() {
        assertEquals("только что", WeatherClient.ageText(0))
        assertEquals("только что", WeatherClient.ageText(59_000))
        assertEquals("5 мин назад", WeatherClient.ageText(5 * 60_000L))
        assertEquals("2 ч назад", WeatherClient.ageText(2 * 60 * 60_000L))
        assertEquals("давно", WeatherClient.ageText(3 * 24 * 60 * 60_000L))
        // Отрицательный возраст (часы устройства ушли назад) не даёт «-1 мин назад».
        assertEquals("только что", WeatherClient.ageText(-5_000))
    }

    private val t0 = 1_765_000_000_000L

    @Test
    fun cacheFromFutureIsNotFresh() {
        assertTrue(WeatherClient.isFresh(t0, t0))
        assertTrue(WeatherClient.isFresh(t0, t0 + WeatherClient.CACHE_TTL_MS))
        assertFalse(WeatherClient.isFresh(t0, t0 + WeatherClient.CACHE_TTL_MS + 1))
        // Снимок сохранён при «убежавших вперёд» часах: раньше считался свежим до их возврата.
        assertFalse(WeatherClient.isFresh(t0 + 60 * 60_000L, t0))
        assertFalse(WeatherClient.isFresh(0L, t0))
    }

    @Test
    fun widgetRefreshFollowsTtlAndRetriesAfterError() {
        val ok = State(tempC = 1.0, feelsC = null, windKmh = null, code = 0, updatedAt = t0)
        assertEquals(WeatherClient.CACHE_TTL_MS, WeatherClient.refreshDelayMs(ok, t0))
        assertEquals(5 * 60_000L, WeatherClient.refreshDelayMs(ok, t0 + 10 * 60_000L))
        // Снимок вот-вот протухнет — не чаще раза в 30 с.
        assertEquals(30_000L, WeatherClient.refreshDelayMs(ok, t0 + WeatherClient.CACHE_TTL_MS - 1_000L))
        // Кэш с ошибкой сети, пустое состояние и метка «из будущего» — повтор через RETRY_MS.
        assertEquals(WeatherClient.RETRY_MS, WeatherClient.refreshDelayMs(ok.copy(error = "HTTP 503"), t0))
        assertEquals(WeatherClient.RETRY_MS, WeatherClient.refreshDelayMs(null, t0))
        assertEquals(WeatherClient.RETRY_MS, WeatherClient.refreshDelayMs(ok.copy(tempC = null), t0))
        assertEquals(WeatherClient.RETRY_MS, WeatherClient.refreshDelayMs(ok, t0 - 60_000L))
    }

    @Test
    fun tempTextHasNoNegativeZero() {
        assertEquals("+21°", WeatherClient.tempText(21.3))
        assertEquals("-4°", WeatherClient.tempText(-4.2))
        assertEquals("0°", WeatherClient.tempText(0.0))
        assertEquals("0°", WeatherClient.tempText(0.4))
        // Было «-0°»: «%.0f» округляет −0.4 до «-0».
        assertEquals("0°", WeatherClient.tempText(-0.4))
        assertEquals("+1°", WeatherClient.tempText(0.5))
        assertEquals("—", WeatherClient.tempText(Double.NaN))
    }
}
