package com.evolute.evodeck.feature

import com.evolute.evodeck.core.power.CamRestFailsafe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Тумблер «Сон без перезагрузки» (evo-camrest.sh): обход холодного старта ГУ
 * из-за непромерзающего EVS/AIS. См. docs/COLD-REBOOT-DIAGNOSIS.md, «Обход без дилера».
 */
class CamRestTest {

    private fun moduleFile(path: String): File =
        listOf(File(path), File("app", path)).firstOrNull { it.exists() }
            ?: error("не найден $path (cwd=${File(".").absolutePath})")

    private val script by lazy { moduleFile("src/main/assets/evodeck/evo-camrest.sh") }

    private fun code(path: String): String =
        moduleFile(path).readText().lineSequence()
            .map { it.substringBefore("//") }
            .joinToString("\n")

    @Test
    fun featureIsToggleWithStartStop() {
        val f = FeatureCatalog.byId("acc_camrest")
        assertNotNull(f)
        f!!
        assertEquals(Kind.TOGGLE, f.kind)
        assertEquals(FeatureCatalog.S_SERVICE, f.section)
        assertEquals("evo-camrest.sh", f.script)
        assertEquals(listOf("start"), f.onArgs)
        assertEquals(listOf("stop"), f.offArgs)
        assertEquals(Risk.CAUTION, f.risk)
        assertTrue(f.requires.contains("root ADB"))
        assertEquals("evo-camrest.sh stop", f.rollback)
        assertEquals(CamRestFailsafe.SCRIPT, f.script)
    }

    @Test
    fun statusFileMatchesScript() {
        assertEquals("status-acc_camrest" to "on", FeatureCatalog.statusMap["acc_camrest"])
        val text = script.readText()
        assertTrue(text.contains("status-acc_camrest"))
    }

    @Test
    fun defaultIsOff() {
        // Состояние тумблеров — prefs "f_<id>" с дефолтом false (DashboardActivity, BootReceiver);
        // спецслучаев «включено по умолчанию» для guard'а быть не должно.
        val dash = code("src/main/java/com/evolute/evodeck/DashboardActivity.kt")
        assertTrue(dash.contains("prefs.getBoolean(\"f_\${it.id}\", false)"))
        assertFalse(dash.contains("f_acc_camrest"))
        val boot = code("src/main/java/com/evolute/evodeck/api/BootReceiver.kt")
        assertTrue(boot.contains("prefs.getBoolean(\"f_\${f.id}\", false)"))
        val failsafe = code("src/main/java/com/evolute/evodeck/core/power/CamRestFailsafe.kt")
        assertTrue(failsafe.contains(".getBoolean(\"f_\${FeatureCatalog.ACC_CAMREST}\", false)"))
    }

    @Test
    fun scriptShipsCleanAndHasAllModes() {
        assertTrue(script.isFile)
        val bytes = script.readBytes()
        assertFalse("BOM", bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte())
        assertFalse("CR в скрипте", bytes.contains('\r'.code.toByte()))
        val text = String(bytes)
        assertTrue(text.startsWith("#!/system/bin/sh"))
        for (mode in listOf("run)", "start)", "stop)", "restart)", "ensure)", "status)")) {
            assertTrue("нет режима $mode", text.contains("    $mode"))
        }
    }

    @Test
    fun scriptStopsAndRestoresEvsServices() {
        val text = script.readText()
        for (s in listOf("ctl.stop \"\$SVC_PROXY\"", "ctl.stop \"\$SVC_EVS\"", "ctl.start \"\$_s\"")) {
            assertTrue("нет $s", text.contains(s))
        }
        assertTrue(text.contains("SVC_EVS=evs_driver"))
        assertTrue(text.contains("SVC_PROXY=ais_v4l2_proxy"))
        assertTrue(text.contains("DVR=com.seres.dvr"))
        assertTrue(text.contains("AVM=com.seres.avm"))
        assertTrue(text.contains("LOGCAT_TAG=CAR.POWER"))
        assertTrue("триггер ACC off", text.contains("*\" state:1,\"*"))
        assertTrue("триггер ON/CANCEL", text.contains("*\" state:0,\"*|*\" state:2,\"*"))
        assertTrue("fallback по экрану", text.contains("mWakefulness"))
        // stop обязан вернуть сервисы, а не только убить watcher
        val stop = text.substringAfter("    stop)").substringBefore(";;")
        assertTrue(stop.contains("stop_watcher"))
        // Подъём клиентов теперь в фоне через spawn_recover (recover ждёт EVS и поднимает DVR/AVM).
        assertTrue("stop должен вернуть сервисы", stop.contains("spawn_recover") || stop.contains("do_wake"))
        // watcher отвязан от adb-сессии, иначе apply повиснет
        assertTrue(text.contains("setsid sh \"\$SELF\" run </dev/null >/dev/null 2>&1 &"))
    }

    @Test
    fun powerGateCallsFailsafeOnScreenOn() {
        val pg = code("src/main/java/com/evolute/evodeck/core/power/PowerGate.kt")
        val screenOn = pg.substringAfter("Intent.ACTION_SCREEN_ON ->").substringBefore("PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED")
        assertTrue(screenOn.contains("CamRestFailsafe.onScreenOn"))
        assertEquals("ensure", CamRestFailsafe.ENSURE)
    }
}
