package com.evolute.evodeck.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class InstallResultPolicyTest {

    @Test
    fun sessionMustBePositive() {
        assertFalse(InstallResultPolicy.sessionValid(-1))
        assertFalse(InstallResultPolicy.sessionValid(0))
        assertTrue(InstallResultPolicy.sessionValid(1))
        assertTrue(InstallResultPolicy.sessionValid(1_234_567_890))
        assertFalse(InstallResultPolicy.sessionValid(Int.MAX_VALUE))
    }

    @Test
    fun onlySystemConfirmActions() {
        assertTrue(InstallResultPolicy.actionAllowed("android.content.pm.action.CONFIRM_INSTALL"))
        assertFalse(InstallResultPolicy.actionAllowed(null))
        assertFalse(InstallResultPolicy.actionAllowed("android.intent.action.VIEW"))
        assertFalse(InstallResultPolicy.actionAllowed("android.intent.action.SEND"))
    }

    @Test
    fun grantFlagsAreStripped() {
        val newTask = 0x10000000
        val dirty = newTask or 0x1 or 0x2 or 0x40 or 0x80
        assertEquals(newTask, InstallResultPolicy.sanitizeFlags(dirty))
    }

    @Test
    fun receiverIsNotExported() {
        val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml"))
            .first { it.exists() }.readText()
        val at = manifest.indexOf(".api.InstallResultReceiver")
        assertTrue(at > 0)
        val tail = manifest.substring(at, manifest.indexOf("/>", at))
        assertTrue(tail, tail.contains("android:exported=\"false\""))
        // BootReceiver без priority: не задерживает BOOT_COMPLETED остальным приложениям.
        val boot = manifest.indexOf(".api.BootReceiver")
        val bootEnd = manifest.indexOf("</receiver>", boot)
        assertFalse(manifest.substring(boot, bootEnd).contains("priority"))
    }
}
