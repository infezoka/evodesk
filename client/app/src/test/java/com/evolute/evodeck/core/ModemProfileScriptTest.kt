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
        assertTrue(z.out, z.out.contains("family=zte at_if= ppp_if= ignore_if= quirks= source=zte/*.rules (family)"))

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
