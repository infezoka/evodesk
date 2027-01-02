package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Проверки правок PR #8 в `evo-modem.sh`: выбор модема (не телефон), цели проверки
 * интернета, сигнал ZTE и расписание проверок.
 */
class ModemFixesScriptTest {

    @get:Rule
    val tmp = PosixShell.tempFolder()

    private val root: String get() = PosixShell.path(tmp.root)

    private fun asset(name: String): File =
        listOf(File("src/main/assets/evodeck/$name"), File("app/src/main/assets/evodeck/$name"))
            .first { it.isFile }

    private fun sandbox(text: String): String =
        text.replace("/dev/evodeck", "$root/dev")
            .replace("/data/local/tmp/evodeck", "$root/base")
            .replace("/sys/bus/usb/devices", "$root/sysusb")
            .replace("/sys/class/net", "$root/sysnet")
            .replace("/dev/ttyUSB", "$root/devttyUSB")
            .replace("/dev/ttyACM", "$root/devttyACM")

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

    private fun eval(code: String): PosixShell.Result {
        val s = script()
        return PosixShell.eval(s.parentFile!!, "EVOMOD_SOURCE_ONLY=1; . '${PosixShell.path(s)}'; $code")
    }

    private fun usbDevice(name: String, vid: String, pid: String, ifaceClass: String, product: String = "") {
        val base = File(tmp.root, "sysusb").apply { mkdirs() }
        val dev = File(base, name).apply { mkdirs() }
        File(dev, "idVendor").writeText(vid)
        File(dev, "idProduct").writeText(pid)
        if (product.isNotEmpty()) File(dev, "product").writeText(product)
        val intf = File(base, "$name:1.0").apply { mkdirs() }
        File(intf, "bInterfaceClass").writeText(ifaceClass)
    }

    @Test
    fun phoneVidsAreRejectedAndModemVidsAreNot() {
        val r = eval(
            "em_usb_phone_vid 05ac; echo apple=\$?; em_usb_phone_vid 18d1; echo google=\$?; " +
                "em_usb_phone_vid 19d2; echo zte=\$?"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("apple=0"))
        assertTrue(r.out, r.out.contains("google=0"))
        assertTrue(r.out, r.out.contains("zte=1"))
    }

    @Test
    fun signalBarsUseRsrpAndRssiThresholds() {
        val r = eval(
            "em_rsrp_bars -75; em_rsrp_bars -108; em_rsrp_bars -125; " +
                "em_rssi_bars -60; em_rssi_bars -100; em_rssi_bars -108; em_rsrp_bars '' || echo bad"
        )
        assertEquals(r.out, 0, r.code)
        val lines = r.out.trim().lines()
        assertEquals("5", lines[0])
        assertEquals("2", lines[1])
        assertEquals("0", lines[2])
        assertEquals("5", lines[3])
        assertEquals("1", lines[4])
        assertEquals("0", lines[5])
        assertEquals("bad", lines[6])
    }

    @Test
    fun internetProbeShortCircuitsAndRejectsUntrustedRedirect() {
        val bin = File(tmp.root, "fakebin").apply { mkdirs() }
        val log = File(tmp.root, "curl.log")
        val curl = File(bin, "curl")
        curl.writeText(
            "#!/bin/sh\n" +
                "printf '%s\\n' \"\$*\" >> '$log'\n" +
                "for a in \"\$@\"; do case \"\$a\" in https://*) url=\"\$a\" ;; esac; done\n" +
                "case \"\$FAKE_MODE:\$url\" in\n" +
                "  first:*ya.ru*) printf '200 \\n' ;;\n" +
                "  second:*ya.ru*) printf '200 \\n' ;;\n" +
                "  redirect:*ya.ru*) printf '302 http://portal.evil.example/login\\n' ;;\n" +
                "  *) printf '000 \\n' ;;\n" +
                "esac\n"
        )
        curl.setExecutable(true)

        val r1 = eval("PATH='$bin':\$PATH FAKE_MODE=first em_internet_ok eth0")
        assertEquals(r1.out, 0, r1.code)
        val calls1 = log.readLines()
        assertEquals("short-circuit: одна проверка до успеха", 1, calls1.size)
        assertTrue(calls1[0].contains("ya.ru"))

        log.writeText("")
        val r2 = eval("PATH='$bin':\$PATH FAKE_MODE=none em_internet_ok eth0")
        assertEquals("при неудаче всех целей — отказ", 1, r2.code)
        assertEquals("перебраны все цели", 3, log.readLines().size)

        log.writeText("")
        val r3 = eval("PATH='$bin':\$PATH FAKE_MODE=redirect em_internet_ok eth0")
        assertEquals("редирект на чужой хост не успех", 1, r3.code)
        assertTrue(log.readLines().any { it.contains("max.ru") })
        assertFalse("редирект не принимается за успех", r3.out.contains("200"))
    }

    @Test
    fun scanPrefersKnownModemOverPhoneRegardlessOfOrder() {
        usbDevice("1-1", "18d1", "0002", "ff", "Pixel Phone")
        usbDevice("1-2", "19d2", "1405", "02", "ZXIC Mobile Boardband")
        usbDevice("1-3", "ffff", "1234", "ff", "Some Widget")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR pid=\$USB_PRODUCT")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=0 known=1 vid=19d2 pid=1405"))
    }

    @Test
    fun scanRejectsPhoneAndUnknownGenericDevice() {
        usbDevice("1-1", "18d1", "0002", "ff", "Pixel Phone")
        usbDevice("1-2", "ffff", "1234", "ff", "Some Widget")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=1 known=0 vid="))
    }

    @Test
    fun scanRejectsAndroidPhoneEvenFromModemVendor() {
        usbDevice("1-1", "12d1", "107e", "ff", "Android Phone")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=1 known=0 vid="))
    }

    @Test
    fun serialBindingIsForbiddenForUnknownDevice() {
        val r = eval(
            "USB_KNOWN=0; USB_VENDOR=19d2; USB_PRODUCT=1405; em_bind_serial_driver; echo rc=\$?"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=1"))
    }

    @Test
    fun moduleStackUsesOwnModulesOnly() {
        val text = asset("evo-modem.sh").readText()
        assertTrue(text.contains("for name in cdc-wdm cdc_ncm huawei_cdc_ncm usbserial usb_wwan option ppp_async"))
        assertFalse(text.contains("f515_rndis"))
        assertFalse(text.contains("usbserialmerged2"))
        assertFalse(text.contains("huawei-modeswitch"))
    }

    @Test
    fun zteSignalKeepsValidValuesOnEmptyResponse() {
        val r = eval(
            "USB_VENDOR=19d2; USB_PRODUCT=1405; ACTIVE_IF=eth0; " +
                "ST_BARS=3; ST_TYPE=LTE; ST_REG=1; ST_OPER=T2; " +
                "em_zte_web_get() { printf '%s' \"\$FAKE\"; }; " +
                "FAKE='{}' em_zte_web_signal 192.168.0.1; " +
                "echo \"a:\$ST_BARS:\$ST_TYPE:\$ST_REG\"; " +
                "FAKE='{\"signalbar\":\"4\",\"network_type\":\"LTE\",\"network_provider\":\"T2\"}' em_zte_web_signal 192.168.0.1; " +
                "echo \"b:\$ST_BARS:\$ST_TYPE:\$ST_REG\"; " +
                "FAKE='{\"lte_rsrp\":\"-108\"}' em_zte_web_signal 192.168.0.1; " +
                "echo \"c:\$ST_BARS:\$ST_TYPE:\$ST_REG\"; " +
                "FAKE='{\"signalbar\":\"0\",\"network_type\":\"NO SERVICE\"}' em_zte_web_signal 192.168.0.1; " +
                "echo \"d:\$ST_BARS:\$ST_TYPE:\$ST_REG\""
        )
        assertEquals(r.out, 0, r.code)
        assertTrue("пустой ответ не затирает значения: ${r.out}", r.out.contains("a:3:LTE:1"))
        assertTrue(r.out, r.out.contains("b:4:LTE:1"))
        assertTrue("фолбэк по RSRP: ${r.out}", r.out.contains("c:2:LTE:1"))
        assertTrue(r.out, r.out.contains("d:0:LTE:0"))
    }

    @Test
    fun zteDoesNotQueryHuaweiSignalEndpoint() {
        val bin = File(tmp.root, "fakebin2").apply { mkdirs() }
        val log = File(tmp.root, "curl2.log")
        val curl = File(bin, "curl")
        curl.writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '$log'\nexit 1\n")
        curl.setExecutable(true)
        val r = eval(
            "PATH='$bin':\$PATH USB_VENDOR=19d2; USB_PRODUCT=1405; PROFILE_FAMILY=zte; " +
                "ACTIVE_MODE=net; ACTIVE_IF=eth0; ST_GW=192.168.0.1; ST_IFACE=eth0; " +
                "em_web_signal 192.168.0.1; echo rc=\$?"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=0"))
        val calls = log.readLines()
        assertFalse("для ZTE не ходим в Huawei API: $calls", calls.any { it.contains("/api/device/signal") })
        assertTrue("вызывается ZTE-запрос: $calls", calls.any { it.contains("goform_get_cmd_process") })
    }

    @Test
    fun activePresentDetectsCarrierLossAndMissingIface() {
        val net = File(tmp.root, "sysnet/eth1").apply { mkdirs() }
        File(net, "carrier").writeText("1\n")
        val r1 = eval("ACTIVE_MODE=net; ST_IFACE=eth1; ACTIVE_USB_NODE=; em_active_present; echo ok=\$?")
        assertEquals(r1.out, 0, r1.code)
        assertTrue(r1.out, r1.out.contains("ok=0"))
        File(net, "carrier").writeText("0\n")
        val r2 = eval("ACTIVE_MODE=net; ST_IFACE=eth1; ACTIVE_USB_NODE=; em_active_present; echo gone=\$?")
        assertTrue(r2.out, r2.out.contains("gone=1"))
        File(net, "carrier").writeText("1\n")
        val r3 = eval("ACTIVE_MODE=net; ST_IFACE=eth2; ACTIVE_USB_NODE=; em_active_present; echo miss=\$?")
        assertTrue(r3.out, r3.out.contains("miss=1"))
    }

    @Test
    fun adaptiveCheckDefaults() {
        val r = eval("echo \"\$CHECK_FAST:\$CHECK_SLOW:\$FAST_WINDOW\"")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("3:15:60"))
        val text = asset("evo-modem.sh").readText()
        assertTrue(text.contains("em_pause_watch"))
        assertTrue(text.contains("em_active_present"))
    }
}
