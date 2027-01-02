package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import org.junit.Assume.assumeTrue

/**
 * Таблица `evo-modem-profiles.tsv` и её чтение демоном: CLI `profile` в изолированной
 * копии `evo-modem.sh`. Правила ModemManager — только данные, без его probe/кода.
 */
class ModemProfileScriptTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val root: String get() = PosixShell.path(tmp.root)

    private fun asset(name: String): File =
        listOf(File("src/main/assets/evodeck/$name"), File("app/src/main/assets/evodeck/$name"))
            .first { it.isFile }

    private fun sandbox(text: String): String =
        text.replace("/dev/evodeck", "$root/dev").replace("/data/local/tmp/evodeck", "$root/base")

    private fun script(): File {
        val dir = File(tmp.root, "base/apply").apply { mkdirs() }
        File(dir, "evo-common.sh").writeText(sandbox(asset("evo-common.sh").readText()))
        File(dir, "evo-modem-profiles.tsv").writeText(asset("evo-modem-profiles.tsv").readText())
        return File(dir, "evo-modem.sh").apply { writeText(sandbox(asset("evo-modem.sh").readText())) }
    }

    @Before
    fun setUp() {
        PosixShell.require()
    }

    private fun profile(vararg args: String): PosixShell.Result = PosixShell.run(script(), "profile", *args)

    private fun cmd(vararg args: String): PosixShell.Result = PosixShell.run(script(), *args)

    @Test
    fun observedHuawei1001HasAtInterfaceAndWinsOverFamilyWildcard() {
        val r = profile("12D1", "1001")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("PROFILE_OK vid=12d1 pid=1001 family=huawei at_if=00 ppp_if= ignore_if= quirks=soft-reset-on-dial-fail,strict-at-if"))
        assertTrue(r.out, r.out.contains("source=local-observed"))
    }

    @Test
    fun exactQuectelAndWildcardZteAndDeviceIgnore() {
        val q = profile("2c7c", "0125")
        assertEquals(q.out, 0, q.code)
        assertTrue(q.out, q.out.contains("family=quectel at_if=02"))

        val z = profile("19d2", "1405")
        assertEquals(z.out, 0, z.code)
        assertTrue(z.out, z.out.contains("family=zte at_if= ppp_if= ignore_if= quirks= source=local-observed"))

        val zfam = profile("19d2", "ffff")
        assertEquals(zfam.out, 0, zfam.code)
        assertTrue(zfam.out, zfam.out.contains("family=zte at_if= ppp_if= ignore_if= quirks= source=zte/*.rules (family)"))

        val ppp = profile("1e0e", "9206")
        assertEquals(ppp.out, 0, ppp.code)
        assertTrue(ppp.out, ppp.out.contains("family=simtech at_if=02 ppp_if=05 ignore_if=03,04"))

        val delay = profile("1546", "1010")
        assertEquals(delay.out, 0, delay.code)
        assertTrue(delay.out, delay.out.contains("ppp_if= ignore_if=02,04,08 quirks=ublox-port-ready-delay=20"))

        val gps = profile("1546", "01a5")
        assertEquals(gps.out, 0, gps.code)
        assertTrue(gps.out, gps.out.contains("family=ublox"))
        assertTrue(gps.out, gps.out.contains("quirks=device-ignore"))

        val mf60 = profile("19d2", "1402")
        assertEquals(mf60.out, 0, mf60.code)
        assertTrue(mf60.out, mf60.out.contains("quirks=ignore-cdc-wdm,ignore-net"))

        val telit = profile("8087", "0911")
        assertEquals(telit.out, 0, telit.code)
        assertTrue(telit.out, telit.out.contains("family=telit"))
        val ambiguous = profile("8087", "ffff")
        assertEquals(ambiguous.out, 1, ambiguous.code)
        assertTrue(ambiguous.out, ambiguous.out.contains("PROFILE_NONE"))

        val none = profile("ffff", "0000")
        assertEquals(none.out, 1, none.code)
        assertTrue(none.out, none.out.contains("PROFILE_NONE"))
    }

    @Test
    fun keyUsesSerialHashWithModelAndVidPidFallback() {
        val bySerial = cmd("_key", "12D1", "1001", "ABC12345", "HUAWEI Mobile")
        assertEquals(bySerial.out, 0, bySerial.code)
        assertTrue(bySerial.out, Regex("KEY_OK key=12d1_1001_[0-9a-f]{8} model=HUAWEI Mobile").matches(bySerial.out.trim()))
        val placeholder = cmd("_key", "12d1", "1001", "0123456789abcdef", "HUAWEI Mobile")
        assertTrue(placeholder.out, placeholder.out.contains("key=12d1_1001_huaweimobile"))
        val noSerial = cmd("_key", "12d1", "1001", "", "HUAWEI Mobile")
        assertTrue(noSerial.out, noSerial.out.contains("key=12d1_1001_huaweimobile"))
        val bare = cmd("_key", "12d1", "1001", "", "")
        assertTrue(bare.out, bare.out.contains("key=12d1_1001 model="))
    }

    @Test
    fun profileConfigDefaultsAutoAndLoadsPerKeyFile() {
        val missing = cmd("_cfgprofile", "12d1_1001_abcdef12")
        assertEquals(missing.out, 0, missing.code)
        assertTrue(missing.out, missing.out.contains("CFG_OK mode=auto apn=internet user= pass_len=0 dial=*99# type=auto"))

        val dir = File(tmp.root, "base/priv/modem-profiles").apply { mkdirs() }
        File(dir, "12d1_1001_abcdef12.conf").writeText(
            "apn_mode=manual\napn=example.apn\nuser=user\npass=p\ndial=*99#\ntype=ppp\n"
        )
        val loaded = cmd("_cfgprofile", "12d1_1001_abcdef12")
        assertEquals(loaded.out, 0, loaded.code)
        assertTrue(loaded.out, loaded.out.contains("CFG_OK mode=manual apn=example.apn user=user pass_len=1 dial=*99# type=ppp"))
    }

    @Test
    fun diagCollectsStateLogsAndMasksCredentials() {
        val base = File(tmp.root, "base")
        val logs = File(base, "logs").apply { mkdirs() }
        val prof = File(base, "priv/modem-profiles").apply { mkdirs() }
        File(base, "modem.state").writeText("enabled=1\nstage=connected\nmodem_key=12d1_1001_abcdef12\nat_port=\n")
        File(logs, "modem.log").writeText("2027-01-01 00:00:00 подключено ppp0 user \"foo bar\" password \"my secret\"\n")
        File(logs, "modem-apply.log").writeText("apply ppp_passwd=topsecret\npass_len=7\n")
        File(logs, "modem-at.log").writeText("port=/dev/ttyUSB2 req=AT+CSQ resp=+CSQ: 20,0\n")
        File(prof, "12d1_1001_abcdef12.conf").writeText("apn_mode=manual\napn=example.apn\nuser=user\npass=secret\ntype=ppp\n")
        val r = cmd("diag")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("=== EvoDeck modem diagnostics ==="))
        assertTrue(r.out, r.out.contains("stage=connected"))
        assertTrue(r.out, r.out.contains("modem_key=***"))
        assertTrue(r.out, r.out.contains("-- 12d1_1001_***.conf"))
        assertTrue(r.out, r.out.contains("user=***"))
        assertTrue(r.out, r.out.contains("pass=***"))
        assertTrue("обычные поля профиля не прячем", r.out.contains("apn=example.apn"))
        assertFalse(r.out, r.out.contains("pass=secret"))
        assertFalse(r.out, r.out.contains("foo bar"))
        assertFalse(r.out, r.out.contains("my secret"))
        assertFalse(r.out, r.out.contains("topsecret"))
        assertFalse(r.out, r.out.contains("12d1_1001_abcdef12.conf"))
        assertTrue("pass_len не принимаем за пароль", r.out.contains("pass_len=7"))
        assertTrue(r.out, r.out.contains("=== end ==="))
    }

    @Test
    fun diagAppendRequiresScriptLogAndCleanMasksQuotedSecrets() {
        val script = script()
        val logs = File(tmp.root, "base/logs").apply { mkdirs() }
        val run = File(tmp.root, "base/run").apply { mkdirs() }
        val out = File(logs, "detail.log")
        val q = PosixShell.path(script)
        val before = PosixShell.eval(
            script.parentFile!!,
            "EVOMOD_SOURCE_ONLY=1; . '$q'; diag_append '$out' 'user=alice pass=secret'"
        )
        assertEquals("gated diag_append сообщает, что запись пропущена", 1, before.code)
        assertFalse("без script-log.on подробный лог не пишется", out.exists())

        File(run, "script-log.on").writeText("")
        val after = PosixShell.eval(
            script.parentFile!!,
            "EVOMOD_SOURCE_ONLY=1; . '$q'; diag_append '$out' 'user=alice pass=secret'; " +
                "printf '%s\\n' 'user \"foo bar\" password \"my secret\"' 'ppp_passwd=topsecret' 'pass_len=7' | diag_clean"
        )
        assertEquals(after.out, 0, after.code)
        assertTrue(out.readText().contains("user=alice"))
        assertTrue(after.out.contains("user ***"))
        assertTrue(after.out.contains("ppp_passwd=***"))
        assertTrue(after.out.contains("pass_len=7"))
        assertFalse(after.out.contains("foo bar"))
        assertFalse(after.out.contains("my secret"))
        assertFalse(after.out.contains("topsecret"))
    }

    @Test
    fun atTraceFilterDropsUnsolicitedSmsAndCallNotifications() {
        val script = script()
        val q = PosixShell.path(script)
        val r = PosixShell.eval(
            script.parentFile!!,
            "EVOMOD_SOURCE_ONLY=1; . '$q'; printf '%s\\n' 'OK' '+CSQ: 20,0' '+CMT: ,24' '0011000B919700000000F60000AA0A0445' " +
                "'+CLIP: \"+79000000000\",145' '+CUSD: 0,\"balance\",15' '+CMTI: \"SM\",1' 'RING' | diag_at_resp_filter"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out.contains("OK"))
        assertTrue(r.out.contains("+CSQ: 20,0"))
        assertFalse(r.out.contains("+CMT"))
        assertFalse(r.out.contains("0011000B"))
        assertFalse(r.out.contains("+79000000000"))
        assertFalse(r.out.contains("balance"))
        assertFalse(r.out.contains("RING"))
    }

    @Test
    fun identFilterDropsSensitiveAtiLinesAndMasksLongNumbers() {
        val script = script()
        val q = PosixShell.path(script)
        val r = PosixShell.eval(
            script.parentFile!!,
            "EVOMOD_SOURCE_ONLY=1; . '$q'; printf '%s\\n' 'Manufacturer: HUAWEI' 'Model: E1550' " +
                "'Revision: 1.0' 'IMEI: 123456789012345' 'Serial: ABC999' '+CMT: ,24' 'secret sms text' 'OK' " +
                "'MAC: 00:11:22:33:44:55' '123456789012345678' 'OK' | diag_ident_filter"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out.contains("Manufacturer: HUAWEI"))
        assertTrue(r.out.contains("Model: E1550"))
        assertTrue(r.out.contains("Revision: 1.0"))
        assertTrue(r.out.contains("***"))
        assertFalse(r.out.contains("123456789012345"))
        assertFalse(r.out.contains("ABC999"))
        assertFalse(r.out.contains("secret sms"))
        assertFalse(r.out.contains("00:11:22:33:44:55"))
        assertFalse(r.out.contains("123456789012345678"))
    }

    @Test
    fun diagRotationKeepsFileUnderThresholdAndModeswitchEarlyFailureIsLogged() {
        val script = script()
        val logs = File(tmp.root, "base/logs").apply { mkdirs() }
        val run = File(tmp.root, "base/run").apply { mkdirs() }
        File(run, "script-log.on").writeText("")
        val big = File(logs, "rot.log")
        big.writeText((1..3000).joinToString("\n") { "line $it " + "x".repeat(80) } + "\n")
        val q = PosixShell.path(script)
        val r = PosixShell.eval(
            script.parentFile!!,
            "EVOMOD_SOURCE_ONLY=1; . '$q'; diag_append '$big' 'tail entry'; " +
                "d='${root}/base/toolbin'; mkdir -p \"\$d\"; " +
                "for c in date mkdir chmod wc tail sed mv rm cat tr flock sleep stat kill ln; do " +
                "p=\$(command -v \"\$c\" 2>/dev/null) && ln -s \"\$p\" \"\$d/\$c\" 2>/dev/null || true; done; " +
                "PATH=\"\$d\"; USB_VENDOR=ffff; USB_PRODUCT=0000; transient_fails=0; em_switch_mode || true"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue("ротация должна уменьшить файл: ${big.length()}", big.length() < 200_000)
        assertTrue(big.readText().contains("tail entry"))
        val ms = File(logs, "modem-modeswitch.log").readText()
        assertTrue(ms.contains("reason=no-tool"))
    }

    @Test
    fun diagIncludesUsbmiscCdcWdmAndRndisModules() {
        val text = asset("evo-modem.sh").readText()
        assertTrue(text.contains("/sys/class/usbmisc/cdc-wdm*"))
        assertTrue(text.contains("rndis|usbnet"))
        assertTrue(text.contains("diag_dmesg_usb_filter"))
    }

    @Test
    fun tsvIsWellFormedAndHasUniqueExactRows() {
        val rows = asset("evo-modem-profiles.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split('\t') }
        assertTrue("ожидаем компактную, но содержательную базу: ${rows.size}", rows.size > 200)
        val hex4 = Regex("[0-9a-f]{4}")
        val hex2 = Regex("[0-9a-f]{2}")
        for (r in rows) {
            assertEquals("8 колонок: $r", 8, r.size)
            assertTrue("VID: $r", hex4.matches(r[0]))
            assertTrue("PID или *: $r", r[1] == "*" || hex4.matches(r[1]))
            assertTrue("семейство: $r", r[2].isNotEmpty() && r[2] != "-")
            for (i in 3..6) assertTrue("пустое поле должно быть '-': $r", r[i].isNotEmpty())
            if (r[3] != "-") assertTrue("at_if: $r", hex2.matches(r[3]))
            if (r[4] != "-") assertTrue("ppp_if: $r", hex2.matches(r[4]))
            if (r[5] != "-") assertTrue("ignore_if: $r", r[5].split(',').all { hex2.matches(it) })
            assertTrue("source: $r", r[7].isNotEmpty() && r[7] != "-")
        }
        val exact = rows.filter { it[1] != "*" }
        assertEquals("дубли VID:PID", exact.size, exact.map { it[0] + ":" + it[1] }.toSet().size)
        val family = rows.filter { it[1] == "*" }
        assertEquals("дубли семейных VID", family.size, family.map { it[0] }.toSet().size)
        assertFalse("05c6 — общий Qualcomm VID, семейный профиль неоднозначен", family.any { it[0] == "05c6" })
    }

    @Test
    fun generatorMatchesCommittedTsv() {
        val script = listOf(
            File("../../scripts/gen-modem-profiles.py"),
            File("../scripts/gen-modem-profiles.py"),
            File("scripts/gen-modem-profiles.py")
        ).firstOrNull { it.isFile }
        assumeTrue("генератор недоступен", script != null)
        val gen = script ?: return
        val out = File(tmp.root, "gen.tsv")
        val launch = runCatching { ProcessBuilder("python3", gen.absolutePath, "--out", out.absolutePath)
            .directory(gen.parentFile.parentFile)
            .redirectErrorStream(true)
            .start() }
        assumeTrue("python3 недоступен", launch.isSuccess)
        val proc = launch.getOrThrow()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, proc.waitFor())
        assertEquals(asset("evo-modem-profiles.tsv").readText(), out.readText())
    }

    @Test
    fun tsvTargetsAreStagedToApply() {
        val targets = StageFiles.targets("evo-modem-profiles.tsv")
        assertEquals(1, targets.size)
        assertEquals("apply/evo-modem-profiles.tsv", targets.single().first)
        assertEquals(0b110100100, targets.single().second)
    }
}
