package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdbEnabledPolicyTest {

    @Test
    fun parsesValueFromSettingsXml() {
        assertEquals("1", AdbEnabledPolicy.parse("name=\"adb_enabled\" value=\"1\"\n"))
        assertEquals("0", AdbEnabledPolicy.parse("name=\"adb_enabled\" value=\"0\""))
        assertEquals("", AdbEnabledPolicy.parse(""))
        assertEquals("", AdbEnabledPolicy.parse("grep: Permission denied"))
    }

    @Test
    fun healOnlyWhenNotConfirmedOne() {
        assertFalse(AdbEnabledPolicy.needsHeal("1"))
        assertTrue(AdbEnabledPolicy.needsHeal("0"))
        assertTrue("неизвестное значение тоже лечим (в фоне)", AdbEnabledPolicy.needsHeal(""))
    }

    @Test
    fun commandsDoNotBlockOnSettingsBinder() {
        assertFalse("чтение не через settings get", AdbEnabledPolicy.READ_CMD.contains("settings get"))
        assertTrue(AdbEnabledPolicy.READ_CMD.contains(AdbEnabledPolicy.SETTINGS_FILE))
        assertTrue("self-heal должен уходить в фон", AdbEnabledPolicy.HEAL_CMD.trimEnd().endsWith("&"))
        assertTrue(AdbEnabledPolicy.HEAL_CMD.contains("</dev/null >/dev/null 2>&1"))
        assertTrue(AdbEnabledPolicy.HEAL_CMD.contains("settings put global adb_enabled 1"))
    }

    /** checkAdb/ensureAdb не должны вызывать settings get/put синхронно. */
    @Test
    fun shellCheckAdbDoesNotCallSettingsSynchronously() {
        val f = listOf(
            File("src/main/java/com/evolute/evodeck/core/AdbShell.kt"),
            File("app/src/main/java/com/evolute/evodeck/core/AdbShell.kt")
        ).first { it.exists() }
        val text = f.readText()
        val from = text.indexOf("fun ensureAdb(")
        val to = text.indexOf("fun shell(cmd: String)", from)
        val body = text.substring(from, to)
        assertFalse(body.contains("\"settings get"))
        assertFalse(body.contains("\"settings put"))
        assertTrue(body.contains("AdbEnabledPolicy.READ_CMD"))
        assertTrue(body.contains("AdbEnabledPolicy.HEAL_CMD"))
        assertFalse("сбой чтения adb_enabled не должен давать Down", body.contains("Down(\"settings get"))
    }
}
