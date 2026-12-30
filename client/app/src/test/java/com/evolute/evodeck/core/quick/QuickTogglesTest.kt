package com.evolute.evodeck.core.quick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистые парсеры [QuickToggles]: вывод `cmd wifi status`/`dumpsys wifi`,
 * `settings get global bluetooth_on`, `getprop` для ADB и яркость 0..255.
 */
class QuickTogglesTest {

    @Test
    fun parsesWifiStatusFromBothSources() {
        assertEquals(true, QuickToggles.parseWifi("Wifi is enabled"))
        assertEquals(false, QuickToggles.parseWifi("Wifi is disabled"))
        // dumpsys wifi пишет через дефис, cmd wifi status — без.
        assertEquals(true, QuickToggles.parseWifi("Wi-Fi is enabled, SSID: home"))
        assertEquals(false, QuickToggles.parseWifi("Wi-Fi is disabled"))
        // Регистр не важен.
        assertEquals(true, QuickToggles.parseWifi("WIFI IS ENABLED"))
        assertNull(QuickToggles.parseWifi(""))
        assertNull(QuickToggles.parseWifi("mWifiEnabled=true"))
        assertNull(QuickToggles.parseWifi("Wi-Fi is turning on"))
    }

    @Test
    fun parsesBluetoothSetting() {
        assertEquals(true, QuickToggles.parseBt("1\n"))
        assertEquals(false, QuickToggles.parseBt("0"))
        assertNull(QuickToggles.parseBt("null"))
        assertNull(QuickToggles.parseBt(""))
        assertNull(QuickToggles.parseBt("true"))
    }

    @Test
    fun adbNeedsPortAndRunningService() {
        assertTrue(QuickToggles.parseAdb("5555", "running"))
        assertTrue(QuickToggles.parseAdb("5037\n", "running\n"))
        assertFalse(QuickToggles.parseAdb("-1", "running"))
        assertFalse(QuickToggles.parseAdb("", "running"))
        assertFalse(QuickToggles.parseAdb("null", "running"))
        assertFalse(QuickToggles.parseAdb("5555", "stopped"))
        assertFalse(QuickToggles.parseAdb("5555", ""))
    }

    @Test
    fun parsesBrightnessWithClamp() {
        assertEquals(128, QuickToggles.parseBrightness("128\n"))
        assertEquals(0, QuickToggles.parseBrightness("0"))
        assertEquals(255, QuickToggles.parseBrightness("255"))
        assertEquals(255, QuickToggles.parseBrightness("300"))
        assertEquals(0, QuickToggles.parseBrightness("-20"))
        assertNull(QuickToggles.parseBrightness("null"))
        assertNull(QuickToggles.parseBrightness(""))
    }

    @Test
    fun percentConversionRoundTrip() {
        assertEquals(0, QuickToggles.toPercent(0))
        assertEquals(100, QuickToggles.toPercent(255))
        assertEquals(50, QuickToggles.toPercent(128))
        assertEquals(0, QuickToggles.fromPercent(0))
        assertEquals(255, QuickToggles.fromPercent(100))
        assertEquals(128, QuickToggles.fromPercent(50))
        // Зажим: слайдер не может уехать за пределы.
        assertEquals(0, QuickToggles.toPercent(-5))
        assertEquals(255, QuickToggles.fromPercent(150))
    }

    @Test
    fun adbServicePortOverridesOrComplementsPersist() {
        // service.adb.tcp.port задан, persist — нет: включено.
        assertTrue(QuickToggles.parseAdb("", "running", "5555"))
        assertTrue(QuickToggles.parseAdb("-1", "running", "5555\n"))
        // persist задан, service пуст: включено.
        assertTrue(QuickToggles.parseAdb("5555", "running", ""))
        // Ни одного положительного порта — выключено.
        assertFalse(QuickToggles.parseAdb("-1", "running", "0"))
        assertFalse(QuickToggles.parseAdb("", "running", ""))
        // adbd не запущен — порт не важен.
        assertFalse(QuickToggles.parseAdb("5555", "stopped", "5555"))
    }

    @Test
    fun adbCommandOnlyEnables() {
        val cmd = QuickToggles.ADB_ENABLE_COMMAND
        assertTrue(cmd.contains("persist.adb.tcp.port 5555"))
        assertTrue(cmd.contains("ctl.restart adbd"))
        // Команды выключения нет: порт -1 отрезал бы EvoDeck от root.
        assertFalse(cmd.contains("-1"))
    }

    @Test
    fun adbTapNeverDisables() {
        assertEquals(QuickToggles.AdbTap.KEEP_ON, QuickToggles.adbTap(true))
        assertEquals(QuickToggles.AdbTap.CONFIRM_ENABLE, QuickToggles.adbTap(false))
        // Неизвестное состояние: перечитать, adbd не перезапускать.
        assertEquals(QuickToggles.AdbTap.RELOAD, QuickToggles.adbTap(null))
    }
}
