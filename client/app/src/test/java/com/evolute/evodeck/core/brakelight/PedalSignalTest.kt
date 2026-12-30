package com.evolute.evodeck.core.brakelight

import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.CompatCatalog
import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.compat.Names260717
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Источник педали для показа: штатный, пойманный или никакого. */
class PedalSignalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val fw = "s1#1"
    private val caught = PedalChoice(fw, "0x21400458", "BCM_X", 2.0, 3.0, 40, "штатный не меняется", 7L)

    @Test
    fun stockSignalIsReadByNameOnBothFirmwares() {
        val old = PedalSource.resolve(null, fw, CarIds.IDENTITY)
        assertEquals(PedalOrigin.STOCK, old.origin)
        assertEquals(VehicleGateway.BRAKE_ID, old.key)
        val new = PedalSource.resolve(null, fw, CarIds.of(Names260717.TABLE))
        assertEquals(PedalOrigin.STOCK, new.origin)
        assertEquals("0x2140014b", new.key)
    }

    @Test
    fun confirmedSignalReplacesStock() {
        val s = PedalSource.resolve(caught, fw, CarIds.IDENTITY)
        assertEquals(PedalOrigin.CAUGHT, s.origin)
        val line = "EVOCAR_T t=1 0x21400143=0 0x21400458="
        assertEquals("штатный молчит, а пойманный нажат", true, s.pressed(line + "3", false))
        assertEquals(false, s.pressed(line + "2", true))
        // Нет сигнала, ошибка чтения, незнакомое значение — «нет данных», а не «отпущена».
        for (v in listOf("ERR", "7", "null")) assertNull(v, s.pressed(line + v, true))
        assertNull(s.pressed("EVOCAR_T t=1 0x21400143=1", true))
    }

    /** На 260717 под прежним номером педали другой сигнал, а номера ламп совпадают с нашими чужими: читаем исходную строку. */
    @Test
    fun caughtSignalIsReadFromTheRawLine() {
        val ids = CarIds.of(Names260717.TABLE)
        val line = "EVOCAR_T t=1 0x21400143=1 0x2140014b=0"
        assertNull(VehicleGateway.parseLine(ids.toReference(line)).raw["0x2140014b"])
        val s = PedalSource.resolve(caught.copy(key = "0x21400143", released = 0.0, pressed = 1.0), fw, ids)
        assertEquals(true, s.pressed(line, VehicleGateway.parseLine(ids.toReference(line)).brake))
    }

    @Test
    fun withoutConfirmedSignalThereIsNoGuess() {
        // Имени педали в таблице прошивки нет, номер свободен: похожий не подбираем.
        val names = Names260717.TABLE.filterValues { it != PedalSource.STOCK_NAME } - VehicleGateway.BRAKE_ID
        val s = PedalSource.resolve(null, fw, CarIds.of(names))
        assertEquals(PedalOrigin.NONE, s.origin)
        assertNull(s.pressed("EVOCAR_T t=1 0x21400143=1", true))
        // Номер занят другим сигналом.
        val taken = names + (VehicleGateway.BRAKE_ID to "VCU_EVRSTATE")
        assertEquals(PedalOrigin.NONE, PedalSource.resolve(null, fw, CarIds.of(taken)).origin)
        // Ловля показала, что штатный молчит, а замену не выбрали.
        val none = PedalSource.resolve(PedalChoice.rejected(fw, "штатный 0x21400143 не меняется: всегда 0", 1L), fw, CarIds.IDENTITY)
        assertEquals(PedalOrigin.NONE, none.origin)
        assertNull(none.pressed("EVOCAR_T t=1 0x21400143=0", false))
        assertTrue(none.text, none.text.contains("не меняется"))
    }

    @Test
    fun choiceBelongsToItsFirmware() {
        val s = PedalSource.resolve(caught, "s1#2", CarIds.IDENTITY)
        assertEquals(PedalOrigin.STOCK, s.origin)
        assertTrue(s.why, s.why.contains("для другой прошивки"))
        assertEquals(PedalOrigin.STOCK, PedalSource.resolve(caught, null, CarIds.IDENTITY).origin)
        val a = Firmware("fp", mapOf("a" to "1", "b" to "2"))
        assertEquals(PedalChoice.firmwareOf(a), PedalChoice.firmwareOf(Firmware("fp", mapOf("b" to "2", "a" to "1"))))
        assertNotEquals(PedalChoice.firmwareOf(a), PedalChoice.firmwareOf(Firmware("fp", mapOf("a" to "1", "b" to "3"))))
        assertFalse("номер правил проверки в ключ не входит", PedalChoice.firmwareOf(a).contains("r${CompatCatalog.REVISION}|"))
    }

    @Test
    fun storeSurvivesRestartAndIgnoresBrokenFile() {
        val store = PedalChoiceStore(tmp.root)
        assertNull(store.get())
        store.set(caught)
        assertEquals(caught, PedalChoiceStore(tmp.root).get())
        val none = PedalChoice.rejected(fw, "строка\nс переносом", 2L)
        store.set(none)
        assertTrue(store.get()!!.rejected)
        for (bad in listOf("", "key=0x1\n", "firmware=a\nkey=0x21400458\nreleased=1.0\npressed=1.0\n", "firmware=a\nkey=rm -rf\nreleased=0\npressed=1")) {
            File(tmp.root, PedalChoiceStore.FILE).writeText(bad)
            assertNull(bad, store.get())
        }
        store.clear()
        assertNull(store.get())
    }

    /** ПТФ-стоп и поездки остаются на штатном сигнале. */
    @Test
    fun stateKeepsStockAndShownPedalApart() {
        val s = VehicleGateway.State(brake = false, pedalSource = PedalSource.resolve(caught, fw, CarIds.IDENTITY), pedalPressed = true)
        assertEquals(true, s.brakePedal)
        assertEquals(false, s.brake)
        assertEquals("снимок не из потока — штатный", true, VehicleGateway.State(brake = true).brakePedal)
        assertNull(s.copy(pedalPressed = null).brakePedal)
    }

    @Test
    fun trailKeepsLastChangesOnly() {
        val t = PedalTrail(3)
        t.feed(1, false)
        assertTrue("первое значение — не переход", t.list().isEmpty())
        listOf(false, true, true, false, null, false).forEachIndexed { i, v -> t.feed(10L + i, v) }
        assertEquals(listOf(false, null, false), t.list().map { it.pressed })
        assertEquals(15L, t.list().first().atMs)
        t.reset()
        t.feed(20, true)
        assertTrue(t.list().isEmpty())
    }
}
