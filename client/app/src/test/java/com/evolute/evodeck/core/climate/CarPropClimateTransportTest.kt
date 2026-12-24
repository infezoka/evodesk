package com.evolute.evodeck.core.climate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CarPropClimateTransportTest {

    @Test
    fun `temperature goes to confirmed vendor property as float`() {
        val cmd = CarPropTransport.command("ID_HVAC_TEMP_FL", "23.50000")
        assertNotNull(cmd)
        assertEquals(listOf("set", "0x21600285", "0", "float", "23.5"), cmd)
    }

    @Test
    fun `other zone uses its own property`() {
        val cmd = CarPropTransport.command("ID_HVAC_TEMP_FR", "22")
        assertEquals(listOf("set", "0x21600284", "0", "float", "22.0"), cmd)
    }

    @Test
    fun `defrost is a toggle key, not a level write`() {
        // 2026-12-19: `s 0x21400366 0` не выключал обдув стекла — это клавиша-тумблер.
        assertNull(CarPropTransport.command("ID_HVAC_DEFROST_NOW", "1"))
        assertEquals(CarPropTransport.DEFROST, CarPropTransport.pressKey("ID_HVAC_DEFROST_NOW"))
        assertEquals("p 0x21400366 1000", CarPropTransport.fifoLine("ID_HVAC_DEFROST_NOW", "0"))
    }

    /** 2026-12-19: 0x21400362 — код режима 1/3/5/7, затем 0; «нажатие» (=1) всегда давало «лицо». */
    @Test
    fun `airflow writes the mode code then releases`() {
        assertNull(CarPropTransport.pressKey("ID_HVAC_BLOWER_MODE"))
        assertEquals(1, CarPropTransport.airflowCode(Airflow.FACE.adapterValue.toString()))
        assertEquals(3, CarPropTransport.airflowCode(Airflow.FACE_FOOT.adapterValue.toString()))
        assertEquals(5, CarPropTransport.airflowCode(Airflow.FOOT.adapterValue.toString()))
        assertNull("только стекло не выставляется (есть отдельный обдув стекла)", CarPropTransport.airflowCode(Airflow.WINDOW.adapterValue.toString()))
        assertNull("ноги+стекло с ГУ не выставляется", CarPropTransport.airflowCode(Airflow.FOOT_WINDOW.adapterValue.toString()))
        assertEquals(
            listOf("s 0x21400362 0 int 5", "s 0x21400362 0 int 0"),
            CarPropTransport.fifoLines("ID_HVAC_BLOWER_MODE", Airflow.FOOT.adapterValue.toString())
        )
        assertNull(CarPropTransport.fifoLine("ID_HVAC_BLOWER_MODE", "2"))
        assertEquals(listOf("p 0x2140035b 1000"), CarPropTransport.fifoLines("ID_HVAC_AUTO_ON", "1"))
    }

    @Test
    fun `airflow sequence writes code, holds, releases and retries release once`() {
        val sent = ArrayList<String>()
        val sleeps = ArrayList<Long>()
        val lines = CarPropTransport.airflowLines(Airflow.FACE.adapterValue.toString())!!
        var releases = 0
        val r = CarPropTransport.airflowSequence(lines, send = { line ->
            sent += line
            if (line.endsWith(" 0")) {
                releases++
                HvacDaemonClient.Reply(releases > 1, "rel$releases")
            } else {
                HvacDaemonClient.Reply(true, "code")
            }
        }, sleep = { sleeps += it })
        assertTrue(r.ok)
        assertEquals(listOf("s 0x21400362 0 int 1", "s 0x21400362 0 int 0", "s 0x21400362 0 int 0"), sent)
        assertEquals(listOf(CarPropTransport.HOLD_MODE_MS.toLong()), sleeps)
    }

    @Test
    fun `airflow sequence without accepted code does not release`() {
        val sent = ArrayList<String>()
        val r = CarPropTransport.airflowSequence(
            CarPropTransport.airflowLines(Airflow.FOOT.adapterValue.toString())!!,
            send = { sent += it; HvacDaemonClient.Reply(false, "down") },
            sleep = { throw AssertionError("пауза без принятого кода") }
        )
        assertFalse(r.ok)
        assertEquals(listOf("s 0x21400362 0 int 5"), sent)
    }

    /**
     * Две конкурентные смены режима (карточка + сценарий): «хвост» первой (запись 0)
     * не может попасть между кодом и сбросом второй — пары код→0 не перемешиваются.
     */
    @Test
    fun `concurrent airflow sequences never interleave`() {
        val sent = java.util.Collections.synchronizedList(ArrayList<String>())
        val send: (String) -> HvacDaemonClient.Reply = { line ->
            sent += line
            HvacDaemonClient.Reply(true, "ok")
        }
        val values = listOf(Airflow.FACE, Airflow.FACE_FOOT, Airflow.FOOT)
        val threads = (0 until 12).map { i ->
            Thread {
                CarPropTransport.airflowSequence(
                    CarPropTransport.airflowLines(values[i % 3].adapterValue.toString())!!,
                    send = send,
                    sleep = { Thread.sleep(3) }
                )
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(24, sent.size)
        sent.chunked(2).forEach { pair ->
            assertFalse("код: ${pair[0]}", pair[0].endsWith(" int 0"))
            assertEquals("за кодом сразу сброс: $sent", "s 0x21400362 0 int 0", pair[1])
        }
    }

    @Test
    fun `toggle keys are mapped`() {
        assertEquals(CarPropTransport.AUTO_KEY, CarPropTransport.pressKey("ID_HVAC_AUTO_ON"))
        assertEquals(CarPropTransport.AC_KEY, CarPropTransport.pressKey("ID_HVAC_AC_ON"))
        assertEquals(CarPropTransport.AIRLET_KEY, CarPropTransport.pressKey("ID_HVAC_RECIRCLE"))
        assertEquals(CarPropTransport.POWER_KEY, CarPropTransport.pressKey("ID_HVAC_POWER_ON"))
        assertEquals(CarPropTransport.REAR_DEFROST_KEY, CarPropTransport.pressKey("ID_HVAC_REAR_DEFROST"))
        assertNull(CarPropTransport.pressKey("ID_HVAC_HEAT"))
    }

    /** Проверено на машине 2026-12-12: клавишам-переключателям нужно 1000 мс, A/C — 300. */
    @Test
    fun `hold time is a full second for toggles and 300 ms for ac and fan`() {
        for (key in listOf(
            "ID_HVAC_POWER_ON", "ID_HVAC_REAR_DEFROST", "ID_HVAC_AUTO_ON",
            "ID_HVAC_DEFROST_NOW", "ID_HVAC_RECIRCLE"
        )) {
            assertEquals("$key: 300 мс не срабатывает", 1_000, CarPropTransport.holdMs(key))
        }
        assertEquals(300, CarPropTransport.holdMs("ID_HVAC_AC_ON"))
        assertEquals(300, CarPropTransport.holdMs("ID_HVAC_HEAT"))
    }

    @Test
    fun `fan uses up and down keys only when the target differs`() {
        assertEquals(CarPropTransport.FAN_UP, CarPropTransport.fanCommand(5, 3))
        assertEquals(CarPropTransport.FAN_DOWN, CarPropTransport.fanCommand(2, 5))
        // Пресеты шлют абсолютную цель: равенство — no-op, а не лишний шаг вверх.
        assertNull(CarPropTransport.fanCommand(3, 3))
        assertNull(CarPropTransport.fanCommand(9, 9))
    }

    @Test
    fun `fan steps go to the absolute target`() {
        assertEquals(List(4) { CarPropTransport.FAN_UP }, CarPropTransport.fanSteps(7, 3))
        assertEquals(List(3) { CarPropTransport.FAN_DOWN }, CarPropTransport.fanSteps(2, 5))
        assertTrue(CarPropTransport.fanSteps(3, 3).isEmpty())
        assertTrue("неизвестный текущий уровень 0: поднимаемся до цели", CarPropTransport.fanSteps(1, 0) == listOf(CarPropTransport.FAN_UP))
    }

    @Test
    fun `fan steps are capped so a stuck readback cannot spin`() {
        assertEquals(
            CarPropTransport.FAN_MAX_STEPS,
            CarPropTransport.fanSteps(9, 0).size
        )
        assertEquals(
            CarPropTransport.FAN_MAX_STEPS,
            CarPropTransport.fanSteps(1, 9, limit = 99).size
        )
        assertTrue(CarPropTransport.fanSteps(1, 9, limit = 0).isEmpty())
        assertTrue(CarPropTransport.fanSteps(9, 0).all { it == CarPropTransport.FAN_UP })
        assertTrue(CarPropTransport.fanSteps(1, 9).all { it == CarPropTransport.FAN_DOWN })
    }

    @Test
    fun `legacy fallback is allowed for direct writes only`() {
        val set = CarPropTransport.fifoSet("ID_HVAC_TEMP_FL", "23.5")!!
        assertTrue(CarPropTransport.fallbackAllowed(set))
        assertTrue(CarPropTransport.fallbackAllowed("s 0x21400366 0 int 1"))

        // Потерянный ack нажатия нельзя повторять legacy-путём: будет двойное нажатие.
        val press = CarPropTransport.fifoPressKey("ID_HVAC_AUTO_ON")!!
        assertFalse(CarPropTransport.fallbackAllowed(press))
        assertFalse(CarPropTransport.fallbackAllowed(CarPropTransport.fifoPress(CarPropTransport.FAN_UP)))
        assertFalse(CarPropTransport.fallbackAllowed(CarPropTransport.fifoPress(CarPropTransport.FAN_DOWN)))
    }

    @Test
    fun `values without command are rejected`() {
        assertNull(CarPropTransport.command("ID_HVAC_BLOWER_LEVEL", "4"))
        assertNull(CarPropTransport.command("ID_HVAC_TEMP_FL", "abc"))
        assertNull(CarPropTransport.command("ID_HVAC_DEFROST_NOW", ""))
    }

    // ---- постоянный демон: строки FIFO (hvac.fifo) ----

    @Test
    fun `toggle keys map to fifo press lines with their hold time`() {
        assertEquals("p 0x2140035b 1000", CarPropTransport.fifoPressKey("ID_HVAC_AUTO_ON"))
        assertEquals("p 0x21400359 300", CarPropTransport.fifoPressKey("ID_HVAC_AC_ON"))
        // Забор воздуха с 300 мс не срабатывал — держим 1 с. Обдув — не нажатие (код режима).
        assertNull(CarPropTransport.fifoPressKey("ID_HVAC_BLOWER_MODE"))
        assertEquals("p 0x21400366 1000", CarPropTransport.fifoPressKey("ID_HVAC_DEFROST_NOW"))
        assertEquals("p 0x21400367 1000", CarPropTransport.fifoPressKey("ID_HVAC_RECIRCLE"))
        assertEquals("p 0x21400364 1000", CarPropTransport.fifoPressKey("ID_HVAC_POWER_ON"))
        assertEquals("p 0x21400363 1000", CarPropTransport.fifoPressKey("ID_HVAC_REAR_DEFROST"))
        assertNull(CarPropTransport.fifoPressKey("ID_HVAC_HEAT"))
    }

    @Test
    fun `fan keys map to fifo press lines`() {
        assertEquals("p 0x2140035c 300", CarPropTransport.fifoPress(CarPropTransport.FAN_UP))
        assertEquals("p 0x2140035d 300", CarPropTransport.fifoPress(CarPropTransport.FAN_DOWN))
    }

    @Test
    fun `direct writes map to fifo set lines`() {
        assertEquals(
            "s 0x21600285 0 float 23.5",
            CarPropTransport.fifoSet("ID_HVAC_TEMP_FL", "23.5")
        )
        assertNull("обдув стекла — нажатие, не прямая запись", CarPropTransport.fifoSet("ID_HVAC_DEFROST_NOW", "1"))
        assertNull(CarPropTransport.fifoSet("ID_HVAC_TEMP_FL", "abc"))
    }

    /** Вентилятор — не прямая запись: направление выбирается по состоянию демона. */
    @Test
    fun `fan level has no direct fifo line`() {
        assertNull(CarPropTransport.fifoLine("ID_HVAC_BLOWER_LEVEL", "4"))
    }

    /** Запасной путь: те же аргументы EvoCar, что и до демона. */
    @Test
    fun `fallback to evo car keeps the old command shape`() {
        assertEquals(
            listOf("set", "0x21600285", "0", "float", "23.5"),
            CarPropTransport.command("ID_HVAC_TEMP_FL", "23.5")
        )
        assertEquals("0x2140035b", CarPropTransport.pressKey("ID_HVAC_AUTO_ON"))
        assertEquals(CarPropTransport.HOLD_AUTO_MS, CarPropTransport.holdMs("ID_HVAC_AUTO_ON"))
        assertEquals(CarPropTransport.HOLD_KEY_MS, CarPropTransport.holdMs("ID_HVAC_DEFROST_NOW"))
        assertEquals(CarPropTransport.HOLD_TOGGLE_MS, CarPropTransport.holdMs("ID_HVAC_AC_ON"))
    }
}

class HvacStateTest {

    @Test
    fun `fan level is read from the daemon state file`() {
        assertEquals(5, HvacState.fan("fan=5\n"))
        assertEquals(9, HvacState.fan("t=1\nfan=9\n"))
        assertEquals(1, HvacState.fan("fan=1"))
    }

    @Test
    fun `missing or broken state is null`() {
        assertNull(HvacState.fan(null))
        assertNull(HvacState.fan(""))
        assertNull(HvacState.fan("other=1\n"))
        assertNull(HvacState.fan("fan=abc\n"))
    }
}
