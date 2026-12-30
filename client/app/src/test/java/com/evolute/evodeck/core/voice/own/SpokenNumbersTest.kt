package com.evolute.evodeck.core.voice.own

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpokenNumbersTest {
    @Test
    fun digits() {
        for ((s, d) in listOf(
            "ленина двадцать пять" to "ленина 25", "дом сто двадцать три корпус два" to "дом 123 корпус 2", "двенадцать дробь один" to "12/1",
            "восьмого марта" to "8 марта", "двадцать пятого октября дом десять" to "25 октября дом 10", "первого мая" to "1 мая",
            "седьмого" to "седьмого", "семь восемь" to "7 8", "двести" to "200", "тридцать" to "30", "дом пять" to "дом 5", "радио" to "радио"
        )) assertEquals(d, SpokenNumbers.toDigits(s))
        assertEquals(22, SpokenNumbers.first("поставь двадцать два градуса"))
        assertNull(SpokenNumbers.first("поставь температуру"))
    }
}
