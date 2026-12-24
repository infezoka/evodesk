package com.evolute.evodeck.core.autostart

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Чистая часть [Autostart]: JSON-список пакетов, дедуп и лимит.
 * Сам запуск идёт через ADB и проверяется на ГУ.
 */
class AutostartListTest {

    @Test
    fun decodeReadsJsonArray() {
        assertEquals(
            listOf("ru.yandex.music", "com.zjinnova.zlink"),
            Autostart.decode("[\"ru.yandex.music\",\"com.zjinnova.zlink\"]")
        )
    }

    @Test
    fun decodeOfEmptyOrBrokenReturnsEmptyList() {
        assertEquals(emptyList<String>(), Autostart.decode(null))
        assertEquals(emptyList<String>(), Autostart.decode(""))
        assertEquals(emptyList<String>(), Autostart.decode("[]"))
    }

    @Test
    fun decodeSupportsLegacyCommaList() {
        assertEquals(
            listOf("com.a", "com.b"),
            Autostart.decode("com.a, com.b\ncom.a")
        )
    }

    @Test
    fun encodeProducesJsonArrayAndRoundTrips() {
        val list = listOf("com.a", "com.b")
        val json = Autostart.encode(list)
        assertEquals("[\"com.a\",\"com.b\"]", json)
        assertEquals(list, Autostart.decode(json))
    }

    @Test
    fun normalizeTrimsDropsBlanksAndDedups() {
        assertEquals(
            listOf("com.a", "com.b"),
            Autostart.normalize(listOf(" com.a ", "", "com.b", "com.a"))
        )
    }

    @Test
    fun normalizeKeepsAtMostTen() {
        val list = (1..15).map { "com.example$it" }
        val out = Autostart.normalize(list)
        assertEquals(Autostart.MAX, out.size)
        assertEquals(list.take(Autostart.MAX), out)
    }

    @Test
    fun decodeAppliesLimit() {
        val json = Autostart.encode((1..15).map { "com.example$it" })
        assertEquals(Autostart.MAX, Autostart.decode(json).size)
    }

    @Test
    fun encodeEscapesQuotes() {
        // Пакеты так не называются, но формат не должен ломаться на странной строке.
        val json = Autostart.encode(listOf("com.a\"b"))
        assertEquals(listOf("com.a\"b"), Autostart.decode(json))
    }
}
