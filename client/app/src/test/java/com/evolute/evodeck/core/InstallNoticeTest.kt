package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Текст предупреждения и его показ перед установкой APK/обновлением EvoDeck. */
class InstallNoticeTest {

    @Test
    fun warningTextExact() {
        assertEquals(
            "Продолжая установку, вы соглашаетесь с тем, что ПО предоставляется «как есть», " +
                "а все риски (сбои ГУ, потеря данных, гарантия) вы берёте на себя",
            InstallNotice.TEXT
        )
    }

    @Test
    fun shownBeforeApkInstallAndSelfUpdate() {
        val dash = listOf(
            File("src/main/java/com/evolute/evodeck/DashboardActivity.kt"),
            File("app/src/main/java/com/evolute/evodeck/DashboardActivity.kt")
        ).first { it.isFile }.readText()

        val install = dash.substringAfter("private fun InstallConfirmDialog(").substringBefore("private fun InfoRow(")
        assertTrue("окно подтверждения установки APK", install.contains("InstallNotice.TEXT"))

        val update = dash.substringAfter("private fun checkUpdate(").substringBefore("private fun doUpdate(")
        assertTrue("подтверждение обновления EvoDeck", update.contains("InstallNotice.TEXT"))
    }
}
