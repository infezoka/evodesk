package com.evolute.evodeck.scenario

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Русские подписи сценариев: в UI не должно быть технических ключей и английских enum'ов.
 */
class ScenarioLabelsTest {

    private val ascii = Regex("[A-Za-z]")

    /** Допустимые латинские обозначения: единица °C, режимы AUTO/A/C и бренд EvoDeck. */
    private fun assertNoEnglish(text: String, what: String) {
        val cleared = text
            .replace("°C", "")
            .replace("AUTO", "")
            .replace("A/C", "")
            .replace("EvoDeck", "")
        assertFalse("$what: английский текст в «$text»", ascii.containsMatchIn(cleared))
        assertTrue("$what: пустая подпись", text.isNotBlank())
    }

    @Test
    fun everyCatalogSignalHasRussianTitle() {
        assertEquals(
            "ключи сигналов уникальны",
            SignalCatalog.ALL.size,
            SignalCatalog.ALL.map { it.key }.distinct().size
        )
        SignalCatalog.ALL.forEach { spec ->
            val label = ScenarioLabels.title(spec)
            assertNoEnglish(label, spec.key)
            assertFalse("${spec.key}: в подписи технический ключ", label.contains(spec.key))
            assertFalse("${spec.key}: в подписи сырой id", label.contains("0x"))
        }
    }

    @Test
    fun titlesCarryRussianUnits() {
        fun titled(key: String) = ScenarioLabels.titled(SignalCatalog.byKey(key)!!)
        assertEquals("Скорость км/ч", titled("speed"))
        assertEquals("Заряд ВВБ %", titled("soc"))
        assertEquals("Температура в салоне °C", titled("batteryTemp"))
        assertEquals("Напряжение на входе зарядки В", titled("voltage"))
        assertEquals("Мощность ВВБ кВт", titled("power"))
        assertEquals("Обороты ДВС об/мин", titled("engineRpm"))
        assertFalse("нет сырых единиц", titled("speed").contains("km/h"))
        assertFalse("нет сырых единиц", titled("voltage").endsWith(" V"))
    }

    @Test
    fun operatorsHaveRussianTitles() {
        CmpOp.values().forEach { op ->
            assertNoEnglish(ScenarioLabels.opTitle(op), op.name)
        }
        assertEquals("больше", ScenarioLabels.opTitle(CmpOp.GT))
        assertEquals("меньше", ScenarioLabels.opTitle(CmpOp.LT))
        assertEquals("равно", ScenarioLabels.opTitle(CmpOp.EQ))
        assertEquals(">", CmpOp.GT.symbol)
        assertEquals("=", CmpOp.EQ.symbol.drop(1))
    }

    @Test
    fun typesAndRisksHaveRussianTitles() {
        SignalType.values().forEach { assertNoEnglish(ScenarioLabels.typeTitle(it), it.name) }
        Risk.values().forEach { assertNoEnglish(ScenarioLabels.riskTitle(it), it.name) }
        assertEquals("да/нет", ScenarioLabels.typeTitle(SignalType.BOOL))
        assertEquals("число", ScenarioLabels.typeTitle(SignalType.DOUBLE))
    }

    @Test
    fun unknownSignalNeverShowsRawKey() {
        assertEquals("Неизвестный сигнал", ScenarioLabels.title("warp"))
        assertEquals("Неизвестный сигнал", ScenarioLabels.title("0xdeadbeef"))
        assertFalse(ScenarioLabels.title("0xdeadbeef").contains("0x"))
    }

    @Test
    fun rawIdOnlyInExpertHint() {
        val speed = SignalCatalog.byKey("speed")!!
        assertFalse("основная подпись без id", ScenarioLabels.title(speed).contains("0x214028c2"))
        assertTrue(
            "экспертная подсказка содержит id",
            ScenarioLabels.expert(speed).contains("0x214028c2")
        )
        assertTrue(ScenarioLabels.expert(speed).contains("км/ч"))
    }

    @Test
    fun valuesAreHumanReadable() {
        assertEquals("20 км/ч", ScenarioLabels.valueText("speed", 20.0))
        assertEquals("—", ScenarioLabels.valueText("speed", Double.NaN))
        assertEquals("да", ScenarioLabels.valueText(SignalCatalog.byKey("brake"), 1.0))
        assertEquals("нет", ScenarioLabels.valueText(SignalCatalog.byKey("brake"), 0.0))
    }

    @Test
    fun featureCatalogTitlesAndValuesAreRussian() {
        ScenarioFeatures.ALL.forEach { f ->
            assertNoEnglish(f.title, f.id)
            f.values.forEach { v -> assertNoEnglish(v.label, "${f.id}=${v.value}") }
        }
    }

    @Test
    fun mediaCommandsAreRussian() {
        MediaCommand.values().forEach { assertNoEnglish(ScenarioLabels.mediaTitle(it), it.name) }
    }

    @Test
    fun featureTextUsesRussianValue() {
        assertEquals("Режим обдува: ноги", ScenarioLabels.featureText("climate.airflow", 2.0))
        assertEquals("Температура, водитель: 22", ScenarioLabels.featureText("climate.temp", 22.0))
        assertEquals("неизвестная функция", ScenarioLabels.featureText("warp.drive", 1.0))
    }
}
