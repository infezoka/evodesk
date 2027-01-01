package com.evolute.evodeck.core.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModemModelsTest {

    @Test
    fun stateParsesAndShowsIconOnlyWhenEnabledAndPresent() {
        val st = ModemStateParser.parse(
            """
            enabled=1
            present=1
            stage=connected
            iface=ppp0
            ip=10.0.0.2
            gw=
            dns=10.0.0.1
            operator=MTS RUS
            nettype=lte
            bars=4
            registered=1
            sim=1
            mode=ppp
            error=
            """.trimIndent()
        )
        assertTrue(st.enabled)
        assertTrue(st.present)
        assertTrue(st.showIcon)
        assertFalse(st.noService)
        assertEquals("LTE", st.typeText)
        assertEquals("подключено: LTE, 4/5", st.statusText())

        val off = st.copy(enabled = false)
        assertFalse(off.showIcon)
        assertEquals("выкл", off.statusText())

        val noSim = st.copy(hasSim = false)
        assertTrue(noSim.noService)
        assertEquals("", noSim.typeText)
        assertEquals("нет SIM", noSim.statusText())

        val noReg = st.copy(registered = false)
        assertTrue(noReg.noService)
        assertEquals("нет сети", noReg.statusText())
    }

    @Test
    fun csqAndDbmMapping() {
        assertTrue(ModemStateParser.barsFromCsq(0) == 0)
        assertEquals(1, ModemStateParser.barsFromCsq(9))
        assertEquals(2, ModemStateParser.barsFromCsq(14))
        assertEquals(3, ModemStateParser.barsFromCsq(19))
        assertEquals(4, ModemStateParser.barsFromCsq(24))
        assertEquals(5, ModemStateParser.barsFromCsq(31))
        assertEquals(0, ModemStateParser.barsFromCsq(99))
        assertEquals(0, ModemStateParser.barsFromCsq(null))
        assertEquals(5, ModemStateParser.barsFromDbm(-60))
        assertEquals(0, ModemStateParser.barsFromDbm(-120))
        assertEquals(4, ModemStateParser.parseCsq("+CSQ: 23,99"))
        assertNull(ModemStateParser.parseCsq("ERROR"))
    }

    @Test
    fun atRegistrationOperatorAndCops() {
        assertTrue(ModemStateParser.parseRegistered("+CREG: 0,1\r\n+CGREG: 0,5"))
        assertFalse(ModemStateParser.parseRegistered("+CREG: 0,2"))
        assertTrue(ModemStateParser.parseSimReady("+CPIN: READY"))
        assertTrue(ModemStateParser.parseSimReady("\r\n+CPIN: READY\r\nOK"))
        assertFalse(ModemStateParser.parseSimReady("+CPIN: SIM PIN"))
        assertFalse(ModemStateParser.parseSimReady("+CPIN: NOT READY"))
        assertFalse(ModemStateParser.parseSimReady("+CPIN: READY\r\nERROR"))
        val cops = "+COPS: 0,0,\"MTS RUS\",7"
        assertEquals("LTE", ModemStateParser.parseCops(cops))
        assertEquals("MTS RUS", ModemStateParser.parseOperator(cops))
        assertEquals("2G", ModemStateParser.parseCops("+COPS: 0,0,\"MTS\",0"))
        assertEquals("3G", ModemStateParser.parseCops("+COPS: 0,0,\"MTS\",2"))
        assertEquals("LTE", ModemStateParser.normalizeNetType("E-UTRAN TDD"))
        assertEquals("5G", ModemStateParser.normalizeNetType("5G NR"))
        assertEquals("LTE", ModemStateParser.normalizeNetType("LTE"))
    }

    @Test
    fun settingsSanitizedAndConfigText() {
        val s = ModemSettings(
            enabled = true,
            apnMode = ApnMode.MANUAL,
            apn = "internet\n",
            user = "u",
            pass = "p\r",
            dial = "",
            type = ModemType.QMI
        ).sanitized()
        assertEquals("internet", s.apn)
        assertEquals("p", s.pass)
        val quoted = ModemSettings(pass = "p\"a\\s s").sanitized()
        assertEquals("p\"a\\s s", quoted.pass)
        assertEquals("*99#", s.dial)
        val text = ModemStore.toConfigText(s)
        assertEquals("enabled=1\n", text)
        val profile = ModemStore.toProfileText(s)
        assertTrue(profile.contains("apn_mode=manual"))
        assertTrue(profile.contains("apn=internet"))
        assertTrue(profile.contains("user=u"))
        assertTrue(profile.contains("pass=p"))
        assertTrue(profile.contains("type=qmi"))
        assertEquals("12d1_1001_ab12cd34", ModemStore.normalizeKey("12d1:1001:ab12cd34"))
        assertEquals("/data/local/tmp/evodeck/priv/modem-profiles/12d1_1001_ab12cd34.conf",
            ModemStore.profilePath("12d1:1001:ab12cd34"))
        assertNull(ModemStore.profilePath(""))
        assertEquals("a_b", ModemStore.normalizeKey("a/b"))
        assertEquals(".._", ModemStore.normalizeKey("../"))
        val dot = ModemStore.profilePath("..")
        assertTrue(dot != null && dot.startsWith(ModemStore.PROFILE_DIR + "/"))
        assertFalse(dot!!.contains("/../"))
    }

    @Test
    fun stateParsesModemIdentity() {
        val st = ModemStateParser.parse("""
            enabled=1
            present=1
            stage=connected
            modem_key=12d1_1001_ab12cd34
            modem_model=HUAWEI Mobile
        """.trimIndent())
        assertEquals("12d1_1001_ab12cd34", st.modemKey)
        assertEquals("HUAWEI Mobile", st.modemModel)
    }

    @Test
    fun ucs2RoundTripAndSmsListParsing() {
        val text = "Привет, мир"
        val hex = ModemAtCodec.toUcs2Hex(text)
        assertEquals(text, ModemAtCodec.fromUcs2Hex(hex))
        val sender = ModemAtCodec.toUcs2Hex("+79991234567")
        val raw = buildString {
            appendLine("+CMGL: 3,\"REC UNREAD\",\"$sender\",,\"26/01/01,12:00:00+12\"")
            appendLine(hex)
            appendLine("OK")
        }
        val list = ModemAtCodec.parseSmsList(raw)
        assertEquals(1, list.size)
        assertEquals(3, list[0].index)
        assertEquals("+79991234567", list[0].sender)
        assertEquals(text, list[0].text)
        assertTrue(list[0].incoming)
        assertEquals("REC UNREAD", list[0].status)
    }

    @Test
    fun ussdParsing() {
        val answer = "*100# balance 123 rub"
        val raw = "+CUSD: 0,\"${ModemAtCodec.toUcs2Hex(answer)}\",15\r\nOK"
        assertEquals(answer, ModemAtCodec.parseUssd(raw))
        assertNull(ModemAtCodec.parseUssd("+CUSD: 4,\"\",15"))
        assertNull(ModemAtCodec.parseUssd("ERROR"))
        assertEquals("Баланс: 100", ModemAtCodec.parseUssd("+CUSD: 0,\"Баланс: 100\",15"))
        // Числовой UCS2-hex без букв A-F и обычная цифровая строка не должны путаться.
        assertEquals("100", ModemAtCodec.decodeQuoted(ModemAtCodec.toUcs2Hex("100"), true))
        assertEquals("100", ModemAtCodec.parseUssd("+CUSD: 0,\"${ModemAtCodec.toUcs2Hex("100")}\",15"))
        assertEquals("1234", ModemAtCodec.decodeQuoted("1234"))
        assertEquals("😀", ModemAtCodec.decodeQuoted(ModemAtCodec.toUcs2Hex("😀"), true))
        assertEquals("你好", ModemAtCodec.decodeQuoted(ModemAtCodec.toUcs2Hex("你好"), true))
        assertEquals("你好，世界", ModemAtCodec.decodeQuoted(ModemAtCodec.toUcs2Hex("你好，世界"), true))
        assertEquals("❤️", ModemAtCodec.decodeQuoted(ModemAtCodec.toUcs2Hex("❤️"), true))
    }

    @Test
    fun hilinkCdataIsNotUnescaped() {
        val xml = "<response><Messages><Message><Index>1</Index><Phone>123</Phone>" +
            "<Content><![CDATA[a &amp; b]]></Content><Date>d</Date><Read>1</Read></Message></Messages></response>"
        val list = ModemAtCodec.parseHilinkSms(xml)
        assertEquals("a &amp; b", list.single().text)
        assertEquals("read", list.single().status)
    }

    @Test
    fun hilinkXmlSmsParsing() {
        val xml = "<response><Messages><Message><Index>7</Index><Phone>+79990000000</Phone>" +
            "<Content>Test &amp; ok</Content><Date>2027-01-01 12:00</Date><Read>0</Read></Message></Messages></response>"
        val list = ModemAtCodec.parseHilinkSms(xml)
        assertEquals(1, list.size)
        assertEquals("+79990000000", list[0].sender)
        assertEquals("Test & ok", list[0].text)
        assertEquals("unread", list[0].status)
    }
}
