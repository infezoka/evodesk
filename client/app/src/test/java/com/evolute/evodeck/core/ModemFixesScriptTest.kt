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
 * интернета, сигнал ZTE, расписание проверок и обнаружение пропажи.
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
            .replace("/sys/class/tty", "$root/sysclasstty")
            .replace("/sys/module", "$root/sysmodule")
            .replace("/dev/ttyUSB", "$root/devttyUSB")
            .replace("/dev/ttyACM", "$root/devttyACM")
            .replace("/dev/cdc-wdm", "$root/devcdcwdm")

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

    private fun usbDevice(name: String, vid: String, pid: String, ifaceClass: String, product: String = "", ifnum: String = "00") {
        val base = File(tmp.root, "sysusb").apply { mkdirs() }
        val dev = File(base, name).apply { mkdirs() }
        File(dev, "idVendor").writeText(vid)
        File(dev, "idProduct").writeText(pid)
        if (product.isNotEmpty()) File(dev, "product").writeText(product)
        val intf = File(base, "$name:1.0").apply { mkdirs() }
        File(intf, "bInterfaceClass").writeText(ifaceClass)
        File(intf, "bInterfaceNumber").writeText(ifnum)
    }

    private fun fakeCurl(name: String, body: String): Pair<File, File> {
        val bin = File(tmp.root, name).apply { mkdirs() }
        val log = File(tmp.root, "$name.log")
        val curl = File(bin, "curl")
        curl.writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '$log'\n$body\n")
        curl.setExecutable(true)
        return bin to log
    }

    @Test
    fun phoneVidsAreRejectedAndModemVidsAreNot() {
        val r = eval(
            "em_usb_phone_vid 05ac; echo apple=\$?; em_usb_phone_vid 18d1; echo google=\$?; " +
                "em_usb_phone_vid 2d95; echo vivo=\$?; em_usb_phone_vid 19d2; echo zte=\$?"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("apple=0"))
        assertTrue(r.out, r.out.contains("google=0"))
        assertTrue(r.out, r.out.contains("vivo=0"))
        assertTrue(r.out, r.out.contains("zte=1"))
    }

    @Test
    fun signalBarsUseRsrpAndRssiThresholdsAndRejectGarbage() {
        val r = eval(
            "em_rsrp_bars -75; em_rsrp_bars -108; em_rsrp_bars -125; " +
                "em_rssi_bars -60; em_rssi_bars -100; em_rssi_bars -108; " +
                "em_rsrp_bars '' || echo bad; " +
                "em_rsrp_bars '-' || echo dash; " +
                "em_rsrp_bars '99' || echo nine; " +
                "em_rssi_bars '--' || echo ddash"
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
        assertEquals("dash", lines[7])
        assertEquals("nine", lines[8])
        assertEquals("ddash", lines[9])
    }

    @Test
    fun internetProbeShortCircuitsAndRejectsUntrustedRedirect() {
        val (bin, log) = fakeCurl(
            "fakebin",
            "for a in \"\$@\"; do case \"\$a\" in https://*) url=\"\$a\" ;; esac; done\n" +
                "case \"\$FAKE_MODE:\$url\" in\n" +
                "  first:*ya.ru*) printf '200 \\n' ;;\n" +
                "  redirect:*ya.ru*) printf '302 http://portal.evil.example/login\\n' ;;\n" +
                "  see:*ya.ru*) printf '303 https://max.ru/\\n' ;;\n" +
                "  portal:*ya.ru*) printf '200 \\n' ;;\n" +
                "  *) printf '000 \\n' ;;\n" +
                "esac"
        )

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

        log.writeText("")
        val r4 = eval("PATH='$bin':\$PATH FAKE_MODE=see em_internet_ok eth0")
        assertEquals("303 на доверенный хост — успех", 0, r4.code)
        assertEquals("short-circuit на 303", 1, log.readLines().size)
    }

    @Test
    fun internetProbeFallsBackToPingWithoutCurl() {
        val bin = File(tmp.root, "pingbin").apply { mkdirs() }
        val log = File(tmp.root, "ping.log")
        val ping = File(bin, "ping")
        ping.writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" >> '$log'\nexit 0\n")
        ping.setExecutable(true)
        val r = eval("PATH='$bin' em_internet_ok eth0")
        assertEquals(r.out, 0, r.code)
        val calls = log.readLines()
        assertEquals("остановка на первом успешном ping", 1, calls.size)
        assertTrue(calls[0].contains("1.1.1.1"))
    }

    @Test
    fun httpTargetTwoHundredWithoutTlsIsRejected() {
        val (bin, _) = fakeCurl("fakebin200", "printf '200 \\n'")
        val r = eval("PATH='$bin':\$PATH em_http_target_ok eth0 http://1.1.1.1")
        assertEquals("http 200 без редиректа — не успех (captive portal)", 1, r.code)
        val r2 = eval(
            "PATH='$bin':\$PATH em_http_target_ok eth0 http://1.1.1.1; echo rc=\$?; " +
                "PATH='$bin':\$PATH em_http_target_ok eth0 https://ya.ru; echo rc2=\$?"
        )
        assertTrue(r2.out.contains("rc=1"))
        assertTrue(r2.out.contains("rc2=0"))
    }

    @Test
    fun scanPrefersKnownModemOverPhoneAndUnknownRegardlessOfOrder() {
        usbDevice("1-1", "ffff", "1234", "ff", "Some Widget")
        usbDevice("1-2", "18d1", "0002", "ff", "Pixel Phone")
        usbDevice("1-3", "19d2", "1405", "02", "ZXIC Mobile Boardband")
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
    fun scanFamilyWildcardDoesNotMakePhoneAModem() {
        usbDevice("1-1", "12d1", "107e", "ff", "HUAWEI P30 Pro")
        usbDevice("1-2", "19d2", "8001", "ff", "ZTE Blade")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=1 known=0 vid="))
    }

    @Test
    fun scanFamilyPhoneRndisIsNotKnownWithoutModemLabel() {
        usbDevice("1-1", "12d1", "107e", "02", "HUAWEI P30")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=1 known=0 vid="))
    }

    @Test
    fun scanExactProfileModemIsKnown() {
        usbDevice("1-1", "19d2", "1405", "02", "ZXIC Mobile Boardband")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR pid=\$USB_PRODUCT")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=0 known=1 vid=19d2 pid=1405"))
    }

    @Test
    fun scanFamilyWildcardWithModemLabelIsKnown() {
        usbDevice("1-1", "19d2", "ffff", "02", "ZTE Mobile Broadband")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR pid=\$USB_PRODUCT")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=0 known=1 vid=19d2 pid=ffff"))
    }

    @Test
    fun scanFamilyWildcardWithMobileLabelAndCdcIsKnown() {
        usbDevice("1-1", "19d2", "ffff", "02", "HUAWEI Mobile")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR pid=\$USB_PRODUCT")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=0 known=1 vid=19d2 pid=ffff"))
    }

    @Test
    fun scanFamilyPhoneWithMobileLabelMtpIsNotKnown() {
        usbDevice("1-1", "12d1", "107e", "ff", "HUAWEI Mobile")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=1 known=0 vid="))
    }

    @Test
    fun scanFirehoseLoaderInterfaceIsSkippedButModemInterfaceKept() {
        usbDevice("1-1", "1508", "1001", "ff", "Qualcomm HS-USB QDLoader 9008", "00")
        val loader = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN")
        assertEquals(loader.out, 0, loader.code)
        assertTrue("устройство загрузчика с if 00 не модем: ${loader.out}", loader.out.contains("rc=1 known=0"))
        File(tmp.root, "sysusb/1-1:1.0/bInterfaceNumber").writeText("01")
        val modem = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN")
        assertTrue("интерфейс 01 профиля — модем: ${modem.out}", modem.out.contains("rc=0 known=1"))
    }

    @Test
    fun scanSkipsQualcommFirehoseLoaderDevices() {
        usbDevice("1-1", "2c7c", "0123", "ff", "Qualcomm HS-USB QDLoader 9008")
        val r = eval("em_scan_usb; echo rc=\$? known=\$USB_KNOWN vid=\$USB_VENDOR")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("rc=1 known=0 vid="))
    }

    @Test
    fun serialBindingIsForbiddenForUnknownDeviceAndPhones() {
        val r = eval(
            "USB_KNOWN=0; USB_VENDOR=19d2; USB_PRODUCT=1405; em_bind_serial_driver; echo a=\$?; " +
                "USB_KNOWN=1; USB_VENDOR=05ac; USB_PRODUCT=1234; em_bind_serial_driver; echo b=\$?; " +
                "USB_KNOWN=1; USB_VENDOR=18d1; USB_PRODUCT=0002; em_bind_serial_driver; echo c=\$?; " +
                "em_dev_belongs_usb /dev/ttyUSB0; echo d=\$?"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("a=1"))
        assertTrue(r.out, r.out.contains("b=1"))
        assertTrue(r.out, r.out.contains("c=1"))
        assertTrue("пустой USB_NODE — не свой порт: ${r.out}", r.out.contains("d=1"))
    }

    @Test
    fun moduleStackLoadsOwnModulesOnlyInOrder() {
        val r = eval(
            "log='$root/ins.log'; : > \"\$log\"; " +
                "em_insmod() { printf '%s\\n' \"\$1\" >> \"\$log\"; return 0; }; " +
                "USB_KNOWN=0; em_load_stack; echo no=\$?; " +
                "USB_KNOWN=1; em_load_stack; echo yes=\$?"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("no=1"))
        assertTrue(r.out, r.out.contains("yes=0"))
        assertEquals(
            listOf("cdc-wdm", "cdc_ncm", "huawei_cdc_ncm", "usbserial", "usb_wwan", "option", "ppp_async"),
            File(tmp.root, "ins.log").readLines()
        )
        val text = asset("evo-modem.sh").readText()
        assertFalse(text.contains("f515_rndis"))
        assertFalse(text.contains("usbserialmerged2"))
        assertFalse(text.contains("huawei-modeswitch"))
    }

    @Test
    fun zteSignalKeepsValidValuesOnEmptyResponse() {
        val r = eval(
            "USB_VENDOR=19d2; USB_PRODUCT=1405; PROFOM=F; PROFILE_FAMILY=zte; ACTIVE_IF=eth0; " +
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
        assertTrue("NO SERVICE очищает тип/палки: ${r.out}", r.out.contains("d:0::0"))
    }

    @Test
    fun zteSignalWorksForOtherZteFamilyPid() {
        val r = eval(
            "USB_VENDOR=19d2; USB_PRODUCT=1254; PROFILE_FAMILY=zte; ACTIVE_IF=eth0; " +
                "ST_BARS=0; ST_TYPE=; ST_REG=0; " +
                "em_zte_web_get() { printf '%s' '{\"signalbar\":\"4\",\"network_type\":\"LTE\"}'; }; " +
                "em_zte_web_signal 192.168.0.1; echo \"\$ST_BARS:\$ST_TYPE:\$ST_REG\""
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("4:LTE:1"))
    }

    @Test
    fun zteDoesNotQueryHuaweiSignalEndpoint() {
        val (bin, log) = fakeCurl("fakebin2", "exit 1")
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
    fun signalRefreshFallsBackToAtWhenWebGivesNothing() {
        val r = eval(
            "ACTIVE_MODE=net; ST_GW=192.168.0.1; ST_IFACE=; " +
                "em_web_signal() { :; }; em_at_signal_probe() { echo \"probe:[\$1]\"; }; " +
                "ST_BARS=0; ST_TYPE=; ST_ATPORT=/dev/ttyX; em_signal_refresh; " +
                "ST_BARS=4; ST_TYPE=LTE; em_signal_refresh; " +
                "ACTIVE_MODE=ppp; PPP_PORT=/dev/ttyP; ST_ATPORT=/dev/ttyA; ST_BARS=0; ST_TYPE=; " +
                "em_pppd_alive() { return 0; }; em_signal_refresh"
        )
        assertEquals(r.out, 0, r.code)
        val lines = r.out.trim().lines()
        assertEquals(lines.toString(), 2, lines.size)
        assertTrue(lines[0], lines[0].contains("probe:[]"))
        assertTrue("ppp пропускает порт pppd: ${lines[1]}", lines[1].contains("probe:[/dev/ttyP]"))
    }

    @Test
    fun atSignalProbePicksFreePortAndParsesCsqCops() {
        File(tmp.root, "devttyUSB0").writeText("x")
        File(tmp.root, "devttyUSB4").writeText("x")
        val d1 = "$root/devttyUSB0"
        val d2 = "$root/devttyUSB4"
        val r = eval(
            "em_lock() { return 0; }; em_unlock() { :; }; " +
                "em_dev_belongs_usb() { return 0; }; em_active_present() { return 0; }; " +
                "em_port_busy() { [ \"\$1\" = '$d1' ]; }; " +
                "em_at_ready() { return 0; }; " +
                "em_at_run() { case \"\$1\" in '$d1') return 1 ;; esac; " +
                "printf '+CSQ: 20,0\\n+COPS: 0,0,\"T2\",7\\n'; }; " +
                "ST_BARS=0; ST_TYPE=; ST_OPER=; ST_ATPORT='$d1'; " +
                "EVOMOD_AT_CANDIDATES='$d1 $d2' em_at_signal_probe ''; echo \"rc=\$?:\$ST_BARS:\$ST_TYPE:\$ST_OPER\""
        )
        assertEquals(r.out, 0, r.code)
        assertTrue("занятый порт пропущен, взят следующий: ${r.out}", r.out.contains("rc=0:4:LTE:T2"))
    }

    @Test
    fun hilinkWebPathDisabledForZte() {
        val r = eval(
            "ST_MODE=net; PROFILE_FAMILY=zte; USB_VENDOR=19d2; em_use_hilink_web; echo zte=\$?; " +
                "PROFILE_FAMILY=huawei; USB_VENDOR=12d1; em_use_hilink_web; echo hw=\$?; " +
                "ST_MODE=ppp; em_use_hilink_web; echo ppp=\$?"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("zte=1"))
        assertTrue(r.out, r.out.contains("hw=0"))
        assertTrue(r.out, r.out.contains("ppp=1"))
    }

    @Test
    fun activePresentDetectsCarrierLossIfaceUsbNodeAndWdm() {
        val net = File(tmp.root, "sysnet/eth1").apply { mkdirs() }
        File(net, "carrier").writeText("1\n")
        val usb = File(tmp.root, "sysusb/4-1").apply { mkdirs() }
        val r1 = eval("ACTIVE_MODE=net; ST_IFACE=eth1; ACTIVE_USB_NODE='$root/sysusb/4-1'; em_active_present; echo ok=\$?")
        assertTrue(r1.out, r1.out.contains("ok=0"))
        File(net, "carrier").writeText("0\n")
        val r2 = eval("ACTIVE_MODE=net; ST_IFACE=eth1; em_active_present; echo gone=\$?")
        assertTrue(r2.out, r2.out.contains("gone=1"))
        File(net, "carrier").writeText("1\n")
        val r3 = eval("ACTIVE_MODE=net; ST_IFACE=eth1; ACTIVE_USB_NODE='$root/sysusb/4-1/../missing'; em_active_present; echo node=\$?")
        assertTrue(r3.out, r3.out.contains("node=1"))
        assertTrue(usb.isDirectory)
        val r4 = eval("ACTIVE_MODE=net; ST_IFACE=eth2; ACTIVE_USB_NODE=; em_active_present; echo miss=\$?")
        assertTrue(r4.out, r4.out.contains("miss=1"))
        val r5 = eval("ACTIVE_MODE=mbim; WDM_NODE='$root/devcdcwdm0'; ACTIVE_USB_NODE=; em_active_present; echo mbim=\$?")
        assertTrue(r5.out, r5.out.contains("mbim=1"))
    }

    @Test
    fun pauseWatchReturnsEarlyWhenModemDisappears() {
        val r = eval(
            "calls=0; em_active_present() { calls=\$((calls + 1)); [ \"\$calls\" -lt 2 ]; }; " +
                "sleep() { :; }; " +
                "em_pause_watch 15; echo ticks=\$calls"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("ticks=2"))
    }

    @Test
    fun pppdHelpersUsePsWithoutReadingProcCmdline() {
        File(tmp.root, "psbin").mkdirs()
        val bin = "$root/psbin"
        File(tmp.root, "ps-raw.txt").writeText("")
        val rawFile = "$root/ps-raw.txt"
        val ps = File(tmp.root, "psbin/ps")
        ps.writeText(
            "#!/bin/sh\n" +
                "if [ -n \"\$FAKE_W_FAIL\" ]; then case \" \$* \" in *\" -w \"*) exit 1 ;; esac; fi\n" +
                "if [ -n \"\$FAKE_FILE\" ]; then cat \"\$FAKE_FILE\"; exit 0; fi\n" +
                "case \" \$* \" in\n" +
                "  *\" PID,ARGS \"*) printf '2147483647 %s file %s %s 115200\\n' \"\${FAKE_CMD:-pppd}\" \"\$FAKE_OPTS\" \"\$FAKE_AT\" ;;\n" +
                "  *) if [ -n \"\$FAKE_NONE\" ]; then printf 'sh /x\\n'; else printf '%s file %s %s 115200\\n' \"\${FAKE_CMD:-pppd}\" \"\$FAKE_OPTS\" \"\$FAKE_AT\"; fi ;;\n" +
                "esac\n"
        )
        ps.setExecutable(true)
        val r = eval(
            "fakerun() { PATH='$bin':\$PATH FAKE_FILE= FAKE_NONE= FAKE_CMD= FAKE_OPTS=/opts FAKE_AT=/dev/ttyUSB0 PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 \"\$@\"; }; " +
                "fakerun em_pppd_alive; echo alive=\$?; " +
                "fakerun em_port_busy /dev/ttyUSB0; echo busy0=\$?; " +
                "fakerun em_port_busy /dev/ttyUSB1; echo busy1=\$?; " +
                "PATH='$bin':\$PATH FAKE_NONE=1 FAKE_FILE= FAKE_CMD= PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_pppd_alive; echo none=\$?; " +
                "PATH='$bin':\$PATH FAKE_NONE= FAKE_FILE= FAKE_CMD=/system/bin/pppd FAKE_OPTS=/opts FAKE_AT=/dev/ttyUSB0 PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_pppd_alive; echo abs=\$?; " +
                "PATH='$bin':\$PATH FAKE_W_FAIL=1 FAKE_NONE= FAKE_FILE= FAKE_CMD= FAKE_OPTS=/opts FAKE_AT=/dev/ttyUSB0 PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_pppd_alive; echo wfallback=\$?; " +
                "printf 'pppd file /opts /dev/other 115200\\n' > '$rawFile'; " +
                "PATH='$bin':\$PATH FAKE_FILE='$rawFile' PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_pppd_alive; echo optsonly=\$?; " +
                "printf 'pppd file /x /dev/other 115200\\n' > '$rawFile'; " +
                "PATH='$bin':\$PATH FAKE_FILE='$rawFile' PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_pppd_alive; echo atmiss=\$?; " +
                "PATH='$bin':\$PATH FAKE_FILE='$rawFile' PPP_OPTS=/opts ST_ATPORT=/dev/other em_pppd_alive; echo atonly=\$?; " +
                "printf 'sh /x\\n' > '$rawFile'; killcalls=0; kill() { killcalls=\$((killcalls+1)); echo \"KILL \$*\"; }; " +
                "PATH='$bin':\$PATH FAKE_FILE='$rawFile' PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_stop_pppd; echo nopid=\$?:\$killcalls; " +
                "printf '2147483641 pppd file /opts /dev/ttyUSB0 115200\\n2147483642 pppd file /opts /dev/ttyUSB1 115200\\n' > '$rawFile'; " +
                "PATH='$bin':\$PATH FAKE_W_FAIL=1 FAKE_FILE='$rawFile' PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_stop_pppd; echo stop2=\$?:\$killcalls; " +
                "printf '2147483643 pppd file /x /y 115200\\n' > '$rawFile'; " +
                "PATH='$bin':\$PATH FAKE_FILE='$rawFile' PPP_OPTS= ST_ATPORT= em_stop_pppd; echo emptycrit=\$?:\$killcalls; " +
                "printf 'pppd file /x /y 115200\\n' > '$rawFile'; " +
                "PATH='$bin':\$PATH FAKE_FILE='$rawFile' PPP_OPTS= ST_ATPORT= em_pppd_alive; echo emptyalive=\$?; " +
                "printf 'sh /x\\n' > '$rawFile'; " +
                "PATH='$bin':\$PATH FAKE_FILE='$rawFile' PPP_OPTS= ST_ATPORT= em_pppd_alive; echo emptyalive_none=\$?; " +
                "printf '2147483645 pppd file /opts /dev/ttyUSB0 115200\\n' > '$rawFile'; " +
                "PATH='$bin':\$PATH FAKE_W_FAIL=1 FAKE_FILE='$rawFile' FAKE_OPTS=/opts FAKE_AT=/dev/ttyUSB0 PPP_OPTS=/opts ST_ATPORT=/dev/ttyUSB0 em_stop_pppd; echo stop=\$?:\$killcalls"
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("alive=0"))
        assertTrue(r.out, r.out.contains("busy0=0"))
        assertTrue(r.out, r.out.contains("busy1=1"))
        assertTrue(r.out, r.out.contains("none=1"))
        assertTrue("pppd с абсолютным путём: ${r.out}", r.out.contains("abs=0"))
        assertTrue("откат без -w: ${r.out}", r.out.contains("wfallback=0"))
        assertTrue("alive с пустыми критериями: ${r.out}", r.out.contains("emptyalive=0"))
        assertTrue("alive без pppd при пустых критериях: ${r.out}", r.out.contains("emptyalive_none=1"))
        assertTrue("совпадение только по PPP_OPTS: ${r.out}", r.out.contains("optsonly=0"))
        assertTrue("чужой порт при заданном PPP_OPTS: ${r.out}", r.out.contains("atmiss=1"))
        assertTrue("совпадение только по ST_ATPORT: ${r.out}", r.out.contains("atonly=0"))
        assertTrue("em_stop_pppd без pppd не убивает: ${r.out}", r.out.contains("nopid=0:0"))
        assertTrue("остановка двух pppd: ${r.out}", r.out.contains("stop2=0:2"))
        assertTrue("пустые критерии останавливают pppd: ${r.out}", r.out.contains("emptycrit=0:3"))
        assertTrue("остановка pppd по ps: ${r.out}", r.out.contains("KILL 2147483641"))
        assertTrue("финальный stop (откат -w, PID-режим): ${r.out}", r.out.contains("stop=0:4"))
        assertTrue("финальный stop убил 2147483645: ${r.out}", r.out.contains("KILL 2147483645"))
        val badLines = asset("evo-modem.sh").readText().lines().filter {
            !it.trimStart().startsWith("#") && it.contains("/proc/") && it.contains("cmdline")
        }
        assertTrue("чтение /proc/*/cmdline: $badLines", badLines.isEmpty())
    }

    @Test
    fun adaptiveWaitUsesFastWindowAndFailures() {
        val r = eval(
            "CHECK_FAST=3; CHECK_SLOW=15; FAST_WINDOW=60; " +
                "fails=0; fast_until=0; echo \"slow=\$(em_connected_wait)\"; " +
                "fast_until=\$(( $(date +%s) + 60 )); echo \"fast=\$(em_connected_wait)\"; " +
                "fast_until=0; fails=2; echo \"fail=\$(em_connected_wait)\""
        )
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("slow=15"))
        assertTrue(r.out, r.out.contains("fast=3"))
        assertTrue(r.out, r.out.contains("fail=3"))
    }

    @Test
    fun adaptiveCheckDefaults() {
        val r = eval("echo \"\$CHECK_FAST:\$CHECK_SLOW:\$FAST_WINDOW:\$PROBE_BUDGET\"")
        assertEquals(r.out, 0, r.code)
        assertTrue(r.out, r.out.contains("3:15:60:4"))
        val text = asset("evo-modem.sh").readText()
        assertTrue(text.contains("em_pause_watch"))
        assertTrue(text.contains("em_drop_active_state"))
    }
}
