package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.scenario.MiniJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Карточка тормоза из vehicle.json: тот же путь, что в `:cluster`. */
class BrakeFrameTest {

    private fun card(json: String, fresh: Boolean = true): BrakeCaption.Card {
        val m = MiniJson.parse(json) as Map<*, *>
        return BrakeFrame.card(fresh) { m[it] }
    }

    /** Файл из пакета логов 26.12.2026 22:07, 260717. */
    @Test
    fun realFileFromTheCar() {
        val c = card(
            """{"speed":0,"power":-1.9416799999999999,"soc":70,"voltage":373.4,"current":0,"climate":22,"batteryTemp":17,"brake":0,""" +
                """"regen":false,"engineRpm":901,"engineRpmProven":true,"batt":-1.9416799999999999,"fogLamp":false,"coolant":73,"gearSel":15}"""
        )
        assertEquals(BrakeCaption.Card(BrakeLampState.IDLE, BrakeCaption.Lines("педаль", "свободна")), c)
    }

    /** Жалоба 27.12.2026: при ненастроенной связи с ПТФ вместо педали было «ошибка». */
    @Test
    fun pedalIsVisibleWhateverFogStopSays() {
        for (note in listOf("ПТФ-стоп: нет связи", "ПТФ-стоп: закрыто", "ПТФ-стоп: защита", "ПТФ-стоп: сбой", "ПТФ-стоп: ошибка")) {
            assertEquals(BrakeCaption.Lines("педаль", "горят", note), card("""{"speed":0,"brake":1,"fogLamp":false,"fogBrakeNote":"$note"}""").lines)
            assertEquals(BrakeCaption.Lines("педаль", "свободна", note), card("""{"speed":0,"brake":0,"fogBrakeNote":"$note"}""").lines)
        }
    }

    @Test
    fun missingPedalIsDashAndFogStaysSeparate() {
        assertEquals(BrakeCaption.Lines("—", null), card("""{"speed":0,"batt":1.0}""").lines)
        assertEquals("null — тоже нет данных", "—", card("""{"brake":null}""").lines.label)
        // Рекуперация без данных о педали: горят ли стопы, неизвестно.
        val c = card("""{"speed":50,"batt":-20.0,"regen":true,"fogLamp":true}""")
        assertEquals(BrakeLampState.UNKNOWN, c.state)
        assertEquals(BrakeCaption.Lines("—", null, "ПТФ: горят"), c.lines)
    }

    @Test
    fun staleFileIsOnlyADash() {
        assertEquals(
            BrakeCaption.Card(BrakeLampState.UNKNOWN, BrakeCaption.Lines("—", null)),
            card("""{"brake":1,"fogLamp":true,"fogBrakeNote":"ПТФ-стоп: горят","autoStopNote":"автостоп: нет"}""", fresh = false)
        )
    }

    @Test
    fun regenAndOldFormat() {
        assertEquals("не горят", card("""{"speed":40,"brake":0,"batt":-20.0,"regen":true}""").lines.note)
        assertEquals("стоит — не рекуперация", "свободна", card("""{"speed":0,"brake":0,"batt":-20.0,"regen":true}""").lines.note)
        assertEquals("без ключа regen", "не горят", card("""{"speed":40,"brake":0,"batt":-3.0,"engineRpm":0}""").lines.note)
        assertEquals("булев brake", "горят", card("""{"brake":true}""").lines.note)
    }

    @Test
    fun oneFeatureNoteFogFirst() {
        assertEquals("ПТФ: горят", BrakeFrame.feature(true, "ПТФ-стоп: горят", "автостоп: тест"))
        assertEquals("ПТФ-стоп: закрыто", BrakeFrame.feature(false, "ПТФ-стоп: закрыто", "автостоп: тест"))
        assertEquals("автостоп: тест", BrakeFrame.feature(null, " ", "автостоп: тест"))
        assertNull(BrakeFrame.feature(false, null, ""))
    }
}
