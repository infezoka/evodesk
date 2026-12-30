package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import com.evolute.evodeck.core.InstallAutoPolicy.State
import java.io.File

class InstallAutoGrantTest {

    @Test
    fun defaultOn() {
        assertTrue(InstallAutoPolicy.enabledFrom(null))
        assertTrue(InstallAutoPolicy.enabledFrom(true))
        assertFalse(InstallAutoPolicy.enabledFrom(false))
    }

    @Test
    fun onlyThirdPartySafePackages() {
        assertEquals(
            listOf("YandexMusicLite.KorenskoyR", "ru.example.filemanager"),
            InstallAutoPlan.candidates(
                listOf("ru.example.filemanager", "YandexMusicLite.KorenskoyR", "", "com.evolute.evodeck", "bad; reboot", "ru.example.filemanager"),
                "com.evolute.evodeck"
            )
        )
    }

    @Test
    fun commandIsAppOpsAllow() {
        assertEquals(
            "appops set --user 0 YandexMusicLite.KorenskoyR REQUEST_INSTALL_PACKAGES allow",
            InstallAutoPlan.command("YandexMusicLite.KorenskoyR", 0)
        )
        assertEquals("appops set --user 10 a.b REQUEST_INSTALL_PACKAGES allow", InstallAutoPlan.command("a.b", 10))
    }

    /** uid 1000 (com.zjinnova.zlink, android.uid.system) и прочие системные — никогда не трогаем. */
    @Test
    fun sharedSystemUidIsNeverGranted() {
        assertFalse(InstallAutoPolicy.grantable(0))
        assertFalse(InstallAutoPolicy.grantable(1000))
        assertFalse(InstallAutoPolicy.grantable(1001))
        assertTrue(InstallAutoPolicy.grantable(10027))
        assertTrue(InstallAutoPolicy.grantable(10048))
        assertTrue(InstallAutoPolicy.grantable(10053))
        assertFalse("uid 1000 второго пользователя", InstallAutoPolicy.grantable(1_001_000))
        assertTrue(InstallAutoPolicy.grantable(1_010_053))
        assertFalse("контакты и медиа живут под общим системным uid", InstallAutoPolicy.grantable(10_012, "android.uid.shared"))
        assertFalse(InstallAutoPolicy.grantable(10_012, "android.media"))
        assertTrue("свой общий uid семейства приложений", InstallAutoPolicy.grantable(10_070, "com.termux"))
        val s = src("java/com/evolute/evodeck/core/InstallAutoGrant.kt")
        assertTrue("системный сосед по uid", "system[ai.uid].orEmpty().all { it == p.packageName }" in s && "p.sharedUserId" in s)
    }

    /** Уже разрешённые (op 66 m=0) не трогаем — повторный appops set убивает приложение. */
    @Test
    fun skipsAlreadyAllowedByAppOpsXml() {
        val xml = """
            <app-ops>
            <pkg n="YandexMusicLite.KorenskoyR"><uid n="10050"><op n="66" m="0" /></uid></pkg>
            <pkg n="com.zjinnova.zlink"><uid n="1000"><op n="66" m="0" /></uid></pkg>
            <pkg n="ru.example.new"><uid n="10060"></uid></pkg>
            <pkg n="ru.example.denied"><uid n="10061"><op n="66" m="1" /></uid></pkg>
            </app-ops>
        """.trimIndent()
        fun state(pkg: String, uid: Int, x: String = xml) = InstallAutoPolicy.stateInXml(x, pkg, uid)
        assertEquals(State.ALLOWED, state("YandexMusicLite.KorenskoyR", 10050))
        assertEquals("запись другого пользователя", State.UNSET, state("YandexMusicLite.KorenskoyR", 1_010_050))
        assertEquals(State.UNSET, state("ru.example.new", 10060))
        assertEquals("запрет — решение человека", State.DENIED, state("ru.example.denied", 10061))
        assertEquals(State.UNSET, state("absent.pkg", 10062))
        assertEquals("запись без режима — по умолчанию", State.UNSET, state("a.b", 10063, "<app-ops><pkg n=\"a.b\"><uid n=\"10063\"><op n=\"66\"><st n=\"1\"/></op></uid></pkg></app-ops>"))
        assertEquals("режим всего uid важнее", State.DENIED,
            state("a.b", 10063, "<app-ops><uid n=\"10063\"><op n=\"66\" m=\"2\"/></uid><pkg n=\"a.b\"><uid n=\"10063\"><op n=\"66\" m=\"0\"/></uid></pkg></app-ops>"))
    }

    /** appops.xml система пишет секунд через десять: «не подтверждено» сразу после выдачи было ложной ошибкой. */
    @Test
    fun delayedFileIsNotAnError() {
        val s = src("java/com/evolute/evodeck/core/InstallAutoGrant.kt")
        assertFalse("не подтверждено" in s)
        assertTrue("на диске пока нет" in s && "if (c in granted) allowed += c.pkg else missing += c" in s)
        assertTrue("обрезанный файл — ничего не менять", com.evolute.evodeck.core.perm.SelfGrantPlan.completeXml(0 to "<app-ops><pkg n=\"a\">", "app-ops") == null)
        assertTrue(com.evolute.evodeck.core.perm.SelfGrantPlan.completeXml(1 to "", "app-ops") == null)
    }

    @Test
    fun throttleOnlyWhenPackagesUnchanged() {
        assertTrue(InstallAutoPolicy.throttled(samePackages = true, sinceMs = 1_000, intervalMs = 5_000))
        assertFalse("новый пакет — сразу", InstallAutoPolicy.throttled(samePackages = false, sinceMs = 1_000, intervalMs = 5_000))
        assertFalse(InstallAutoPolicy.throttled(samePackages = true, sinceMs = 5_000, intervalMs = 5_000))
        assertFalse("нет зации пакетов — не ждём", InstallAutoPolicy.throttled(samePackages = true, sinceMs = -1, intervalMs = 5_000))
    }

    @Test
    fun asyncNeedsScreenAndNoOtherRun() {
        assertTrue(InstallAutoPolicy.shouldEnsure(true, false, true))
        assertFalse(InstallAutoPolicy.shouldEnsure(false, false, true))
        assertFalse(InstallAutoPolicy.shouldEnsure(true, true, true))
        assertFalse("выключен экран — нет ADB", InstallAutoPolicy.shouldEnsure(true, false, false))
    }

    private fun src(path: String): String = listOf(File("src/main"), File("app/src/main"), File("client/app/src/main"))
        .map { File(it, path) }.first { it.isFile }.readText()

    @Test
    fun wiredIntoBootHomeKeeperAndUi() {
        assertTrue("InstallAutoGrant.FEATURE_ID" in src("java/com/evolute/evodeck/feature/FeatureCatalog.kt"))
        assertTrue("InstallAutoGrant.ensure" in src("java/com/evolute/evodeck/api/BootReceiver.kt"))
        assertTrue("InstallAutoGrant.FEATURE_ID" in src("java/com/evolute/evodeck/api/BootReceiver.kt"))
        assertTrue("InstallAutoGrant.ensureAsync" in src("java/com/evolute/evodeck/ui/home/HomeActivity.kt"))
        assertTrue("InstallAutoGrant.ensureAsync" in src("java/com/evolute/evodeck/core/keep/FeatureKeeper.kt"))
        assertTrue("InstallAutoGrant.apply" in src("java/com/evolute/evodeck/core/CapabilityExecutor.kt"))
        assertTrue("InstallAutoGrant.apply" in src("java/com/evolute/evodeck/core/Applier.kt"))
    }

    /** Только appops для установки APK сторонних uid>=10000; авто, CarProperty, SELinux не трогаем. */
    @Test
    fun doesNotTouchCarOrPersistenceOfOtherApps() {
        val s = src("java/com/evolute/evodeck/core/InstallAutoGrant.kt")
        for (bad in listOf("CarProperty", "EvoCar", "setenforce", "SelinuxWindow", "WriteGate", "settings put", "appops reset",
            "pm grant", "pm revoke", "force-stop"))
            assertFalse("$bad", s.contains(bad))
        assertTrue("фильтр uid >= 10000", s.contains("uid % PER_USER >= 10_000"))
        assertTrue("сверка с appops.xml", s.contains("appOpModesFromXml") && s.contains("completeXml"))
        assertTrue("недостающие отдельно и через PermExec.wrap", s.contains("PermExec.wrap(InstallAutoPlan.command"))
        assertFalse("никаких пачек appops", s.contains("PermExec.batchScript"))
    }
}
