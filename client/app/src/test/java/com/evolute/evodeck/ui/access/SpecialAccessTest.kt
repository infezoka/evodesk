package com.evolute.evodeck.ui.access

import android.provider.Settings
import com.evolute.evodeck.core.perm.PermExec
import com.evolute.evodeck.core.perm.PermissionManager
import com.evolute.evodeck.core.perm.PermissionManager.Item
import com.evolute.evodeck.core.perm.PermissionManager.Kind
import com.evolute.evodeck.core.perm.PermissionManager.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Запросы взяты из манифестов прошивки SW2.29 и кода Yandex Music Lite и штатного установщика. */
class SpecialAccessTest {

    private val self = "com.evolute.evodeck"
    private val lite = "YandexMusicLite.KorenskoyR"

    private fun report(a: SpecialAccess, state: State, detail: String = "", already: Boolean = false) = PermissionManager.Report(
        lite, 0, listOf(Item(a.op, "", Kind.APPOP, true, state, detail, already)), granted = 1, skipped = 0, failures = 0
    )

    @Test
    fun actionsAreTheRealAndroidOnes() {
        assertEquals(SpecialAccess.ALL_FILES, SpecialAccess.of(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION))
        assertEquals(SpecialAccess.ALL_FILES, SpecialAccess.of(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        assertEquals(SpecialAccess.INSTALL_APPS, SpecialAccess.of(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
        for (a in listOf(null, "", "android.intent.action.MAIN", Settings.ACTION_MANAGE_OVERLAY_PERMISSION)) assertNull(a, SpecialAccess.of(a))
    }

    /** Каждый запрос выдаёт ровно один доступ, и PermissionManager его знает. */
    @Test
    fun eachScreenGrantsOneKnownOp() {
        assertEquals(listOf("MANAGE_EXTERNAL_STORAGE", "REQUEST_INSTALL_PACKAGES"), SpecialAccess.entries.map { it.op })
        assertEquals("номера ops из services.jar прошивки", listOf(92, 66), SpecialAccess.entries.map { PermExec.OP_NUMBERS[it.op] })
    }

    @Test
    fun packageFromRequestWinsOverCaller() {
        fun pkg(scheme: String?, part: String?, caller: String? = null, ref: String? = null) = SpecialAccess.pkgFrom(scheme, part, caller, ref, self)
        assertEquals("установщик просит за другое приложение", lite, pkg("package", lite, caller = "com.android.packageinstaller"))
        assertEquals(lite, pkg(null, null, caller = lite, ref = "other.app"))
        assertEquals(lite, pkg(null, null, ref = lite))
        assertNull("непонятно кому", pkg(null, null))
        assertNull("чужая схема не подменяется отправителем", pkg("https", "a.b", caller = lite))
        assertNull("битый пакет не подменяется отправителем", pkg("package", "a.b; reboot", caller = lite))
        assertNull("себе доступ выдаёт SelfGrant", pkg(null, null, caller = self))
        assertNull("имя уходит в shell", pkg(null, null, ref = "a.b\$(id)"))
    }

    @Test
    fun questionNamesAppAndConsequences() {
        val files = SpecialAccess.ALL_FILES.message("Музыка", lite, installOff = true)
        assertTrue(files, files.contains("«Музыка» хочет") && files.contains("удалять") && files.contains(lite) && files.contains("Отозвать"))
        assertFalse("к файлам тумблер установки не относится", files.contains(SpecialAccess.INSTALL_OFF))
        val install = SpecialAccess.INSTALL_APPS.message("Музыка", lite, installOff = false)
        assertTrue(install, install.contains("закроет приложение, EvoDeck откроет его снова."))
        val byInstaller = SpecialAccess.INSTALL_APPS.message("Музыка", lite, installOff = false, forItself = false)
        assertTrue(byInstaller, byInstaller.contains("закроет приложение.") && !byInstaller.contains("откроет"))
        assertFalse(install.contains(SpecialAccess.INSTALL_OFF))
        assertTrue(SpecialAccess.INSTALL_APPS.message("Музыка", lite, installOff = true).contains(SpecialAccess.INSTALL_OFF))
    }

    /** Успех — только подтверждённый: от него зависит RESULT_OK, по которому установщик продолжает работу. */
    @Test
    fun resultTellsTheTruth() {
        for (a in SpecialAccess.entries) {
            assertTrue(a.isGranted(report(a, State.GRANTED)))
            assertTrue("уже было выдано — тоже успех", a.isGranted(report(a, State.GRANTED, already = true)))
            for (s in listOf(State.DENIED, State.UNKNOWN, State.SKIPPED)) assertFalse(a.isGranted(report(a, s)))
        }
        val i = SpecialAccess.INSTALL_APPS
        assertEquals("Музыка: установка приложений разрешена", i.done("Музыка", report(i, State.GRANTED), installOff = false))
        assertTrue("тумблер не включаем, но говорим о нём", i.done("Музыка", report(i, State.GRANTED), installOff = true).endsWith(SpecialAccess.INSTALL_OFF))
        val f = SpecialAccess.ALL_FILES
        assertEquals("Музыка: доступ ко всем файлам разрешён", f.done("Музыка", report(f, State.GRANTED), installOff = true))
        assertEquals("Музыка: не удалось — команда зависла", f.done("Музыка", report(f, State.DENIED, "команда зависла"), installOff = false))
        assertTrue(f.done("Музыка", report(f, State.UNKNOWN), installOff = false).contains("не подтверждено"))
        assertFalse("чужой пункт отчёта — не успех", f.isGranted(report(i, State.GRANTED)))
    }

    /** Процесс закрывается только при смене доступа к установке; без повторного запуска человек остался бы на рабочем столе. */
    @Test
    fun closedAppIsReopened() {
        assertTrue(SpecialAccess.asksForItself(null, lite) && SpecialAccess.asksForItself(lite, lite))
        assertFalse(SpecialAccess.asksForItself("com.android.packageinstaller", lite))
        val i = SpecialAccess.INSTALL_APPS
        assertTrue(i.reopens(report(i, State.GRANTED), forItself = true))
        assertFalse("установщик продолжит сам", i.reopens(report(i, State.GRANTED), forItself = false))
        assertFalse("доступ уже был — приложение живо", i.reopens(report(i, State.GRANTED, already = true), forItself = true))
        for (s in listOf(State.DENIED, State.UNKNOWN)) assertFalse(i.reopens(report(i, s), forItself = true))
        val f = SpecialAccess.ALL_FILES
        assertFalse("выдача файлов процесс не закрывает", f.reopens(report(f, State.GRANTED), forItself = true))
    }

    private fun source(path: String): File = listOf(File("src/main/$path"), File("app/src/main/$path")).first { it.isFile }

    private fun Element.all(tag: String): List<Element> = getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }

    @Test
    fun manifestAnswersBothFormsOfRequest() {
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(source("AndroidManifest.xml")).documentElement
        fun find(name: String) = root.all("activity").single { it.getAttribute("android:name") == ".ui.access.$name" }
        val a = find("SpecialAccessActivity")
        assertEquals("true", a.getAttribute("android:exported"))
        assertEquals("true", a.getAttribute("android:excludeFromRecents"))
        assertTrue("не в задаче EvoDeck", a.hasAttribute("android:taskAffinity") && a.getAttribute("android:taskAffinity").isEmpty())
        val (withPkg, bare) = a.all("intent-filter").partition { it.all("data").isNotEmpty() }
        fun actions(f: List<Element>) = f.single().all("action").map { it.getAttribute("android:name") }.toSet()
        assertEquals(
            setOf(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES), actions(withPkg)
        )
        assertEquals(listOf("package"), withPkg.single().all("data").map { it.getAttribute("android:scheme") })
        assertEquals(setOf(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION, Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES), actions(bare))
        assertEquals("экран и манифест — об одном", SpecialAccess.entries.flatMap { it.actions }.toSet(), actions(withPkg) + actions(bare))
        for (f in withPkg + bare) assertEquals(listOf("android.intent.category.DEFAULT"), f.all("category").map { it.getAttribute("android:name") })
        val overlay = find("OverlayAccessActivity").all("action").map { it.getAttribute("android:name") }
        assertTrue("два экрана на один запрос дали бы выбор приложения", overlay.none { SpecialAccess.of(it) != null })
        val own = root.all("uses-permission").map { it.getAttribute("android:name") }
        assertTrue("доступ ко всем файлам самому EvoDeck не нужен", own.none { it.endsWith(SpecialAccess.ALL_FILES.op) })
        assertTrue("обновление без ADB: без права системный установщик откажет (SystemInstaller)", own.any { it.endsWith(SpecialAccess.INSTALL_APPS.op) })
    }

    /** Выдача — только из кнопки, без окон SELinux, записи в машину и включения тумблера установки за пользователя. */
    @Test
    fun nothingHappensWithoutTheButton() {
        val src = source("java/com/evolute/evodeck/ui/access/SpecialAccessActivity.kt").readText()
        assertEquals(1, Regex("""-> grant\(access""").findAll(src).count())
        assertTrue(src.contains("setPositiveButton(\"Разрешить\") { _, _ -> grant(access, pkg, label, installOff, forItself) }"))
        assertTrue("выдаём только запрошенное", src.contains("only = setOf(access.op)"))
        assertTrue("установщику нужен RESULT_OK", src.contains("if (ok) setResult(RESULT_OK)"))
        for (w in listOf("SelinuxWindow", "setenforce", "WriteGate", "EvoCar", "InstallAllowBridge.ensure", "evo-installallow", ".edit("))
            assertFalse(w, src.contains(w))
    }
}
