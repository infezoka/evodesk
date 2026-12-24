package com.evolute.evodeck.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Сводка «чёрного экрана» на настоящем фрагменте пакета (прошивка 260717, 26.12.2026) и на неполном выводе. */
class ScreenDiagTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val real = listOf(File("src/test/resources/diag"), File("app/src/test/resources/diag"))
        .map { File(it, "black-screen-260717.txt") }.first { it.isFile }.readText()
    private val thirdParty = "com.example.fullscreen"

    @Before
    @After
    fun reset() {
        ScreenDiag.own = { null }
        Journal.clear()
    }

    /** Окно в полном виде `dumpsys` Android 11. */
    private fun win(
        i: Int, title: String, size: String = "fillxfill", type: String = "APPLICATION_OVERLAY", extra: String = "", pkg: String? = null,
        fl: String = "NOT_FOCUSABLE NOT_TOUCHABLE HARDWARE_ACCELERATED", frame: String? = null, shown: Boolean = true, display: Int = 0
    ) = buildString {
        append("  Window #$i Window{a$i u0 $title}:\n    mDisplayId=$display rootTaskId=1 mSession=Session{1 2:u0a3} mClient=x\n")
        if (pkg != null) append("    mOwnerUid=10123 showForAllUsers=false package=$pkg appop=SYSTEM_ALERT_WINDOW\n")
        append("    mAttrs={(0,0)($size) gr=TOP START sim={adjust=pan} ty=$type fmt=TRANSLUCENT$extra\n      fl=$fl\n      pfl=X}\n")
        if (frame != null) append("    mFrame=$frame last=$frame\n")
        append("    mHasSurface=$shown isReadyForDisplay()=$shown mWindowRemovalAllowed=false\n    isOnScreen=$shown\n")
    }

    private val app = win(90, "com.x/com.x.Main", type = "BASE_APPLICATION")

    // ------------------------------------------------------------ настоящий фрагмент

    @Test
    fun realWindowsAreParsed() {
        val w = ScreenDiag.windows(real)
        assertEquals((0..26).toList(), w.map { it.index })
        val top = w[5]
        assertEquals(thirdParty, top.pkg)
        assertEquals("APPLICATION_OVERLAY fill fill TRANSLUCENT", "${top.type} ${top.w} ${top.h} ${top.fmt}")
        assertEquals(true, top.visible)
        assertEquals("1054 wrap", "${w[9].w} ${w[9].h}")
        assertEquals("com.seres.launcher", w[15].pkg)
        assertEquals("обои не готовы к показу", false, w[18].visible)
        assertNull("заголовок — не пакет", w[21].pkg)
        assertEquals(0.72f, w[22].alpha)
        assertTrue(w[18].mainDisplay && !w[19].mainDisplay && !w[26].mainDisplay)
    }

    @Test
    fun realBundleNamesTheOverlay() {
        val s = ScreenDiag.summary(real, ScreenDiag.Own(overlayAllowed = true, dimPercent = 0))
        assertEquals(1, s.warnings.size)
        assertTrue(s.warnings[0], s.warnings[0].startsWith("поверх экрана чужое полноэкранное окно: $thirdParty, окно #5 APPLICATION_OVERLAY fillxfill fmt=TRANSLUCENT alpha=1.0. "))
        assertTrue(s.text, s.text.startsWith("ВНИМАНИЕ: поверх экрана чужое"))
        for (line in listOf(
            "экран: включён, mWakefulness=Awake",
            "подсветка: 0.398 (≈102/255); последняя пользовательская 0.0; режим авто; причина manual",
            "слой затемнения EvoDeck: нет",
            "кнопка выхода: нет; BarsRefreshActivity: нет",
            "полосы (затемнение полос меняет их alpha): верхняя alpha=1.0, нижняя alpha=1.0",
            "EvoDeck по настройкам: доступ «поверх других окон» есть, затемнение выкл",
            "  пакет неизвестен, заголовок «ClusterTurnGlow»: окно #22 APPLICATION_OVERLAY fillxfill fmt=TRANSLUCENT alpha=0.72, не показано, другой экран"
        )) assertTrue("$line\n---\n${s.text}", line in s.text.lines())
        assertEquals("окон 27; чужие на весь экран: $thirdParty; слой EvoDeck: нет; подсветка 0.398 (≈102/255)", s.brief)
    }

    // ------------------------------------------------------------ пустой и усечённый вывод

    @Test
    fun emptyOutputIsNotAVerdict() {
        for (t in listOf("", "\n===== power =====\nerr timeout\n\n===== windows =====\n\n", "Can't find service: window")) {
            val s = ScreenDiag.summary(t)
            assertTrue(s.warnings.isEmpty())
            assertTrue(s.text, s.text.startsWith("Список окон пуст или не прочитан"))
            assertTrue(s.text, "слой затемнения EvoDeck: неизвестно, список окон не прочитан" in s.text)
            assertTrue(s.text, "подсветка: ?; последняя пользовательская ?; режим ?" in s.text)
            assertTrue(s.brief, "чужие на весь экран: ?" in s.brief)
        }
    }

    /** Обрыв на любом символе не роняет разбор; раньше окна #5 вывод честно назван обрезанным. */
    @Test
    fun truncatedOutput() {
        for (n in 0..real.length step 37) ScreenDiag.summary(real.take(n))
        val before = ScreenDiag.summary(real.substringBefore("  Window #5"))
        assertTrue(before.text, before.text.startsWith("Список окон обрезан") && "в обрезанном списке не найден" in before.text)
        val half = ScreenDiag.summary(real.substringBefore("ty=APPLICATION_OVERLAY"))
        assertTrue("тип не дочитан — не обвиняем", half.warnings.isEmpty())
        val noState = ScreenDiag.summary(real.substringBefore("Window #6").substringBeforeLast("    mHasSurface"))
        assertTrue("видимость не дочитана — не обвиняем", noState.warnings.isEmpty())
        assertTrue(noState.text, "$thirdParty: окно #5" in noState.text && "видимость неизвестна" in noState.text)
    }

    // ------------------------------------------------------------ другие прошивки и состояния

    @Test
    fun fullDumpGivesOwnerFlagsAndFrame() {
        val s = ScreenDiag.summary(
            win(0, "Night +7 900 123-45-67 a@b.ru", size = "1920x1080", type = "2038", pkg = "org.night", extra = " alpha=0.6", frame = "[0,0][1920,1080]") + app
        )
        assertTrue(s.text, "org.night: окно #0 APPLICATION_OVERLAY 1920x1080 (1920x1080) fmt=TRANSLUCENT alpha=0.6, касания пропускает" in s.text)
        assertEquals(1, s.warnings.size)
        val hidden = ScreenDiag.summary(win(0, "Night +7 900 123-45-67 a@b.ru") + app).text
        assertTrue(hidden, "заголовок «Night … …»" in hidden && "900" !in hidden && "b.ru" !in hidden)
    }

    /** Android 10 и раньше: одна строка, `WM.LayoutParams`, шестнадцатеричные флаги, яркость целым числом. */
    @Test
    fun oldFormats() {
        val t = "Window #3 Window{1f u0 org.night paused=false}:\n" +
            "mAttrs=WM.LayoutParams{(0,0)(match_parentxmatch_parent) ty=TYPE_SYSTEM_OVERLAY fmt=TRANSLUCENT alpha=0.5 fl=0x1000318 pfl=0x0}\n" +
            "mViewVisibility=0x0 mHaveFrame=true\n" + app + "mScreenBrightness=51\nmScreenBrightnessModeSetting=0\nmState=ON\n"
        val s = ScreenDiag.summary(t)
        assertTrue(s.text, "org.night: окно #3 SYSTEM_OVERLAY fillxfill fmt=TRANSLUCENT alpha=0.5, fl=0x1000318" in s.text)
        assertEquals(1, s.warnings.size)
        assertTrue(s.text, "подсветка: 0.200" in s.text && "режим ручной" in s.text)
        assertEquals("1 из 255, а не вся шкала", 1 / 255f, ScreenDiag.light("mScreenBrightness=1").level)
        assertNull(ScreenDiag.light("mScreenBrightness=NaN\nmScreenBrightnessDefault=0.4").level)
    }

    @Test
    fun noFalseAccusations() {
        val quiet = win(0, "SystemUIOverlayWindow", type = "NAVIGATION_BAR_PANEL") + // не поверх программ
            win(1, "com.seres.avm", pkg = "com.seres.avm") + // штатное
            win(2, "org.night", shown = false) + win(3, "org.night", extra = " alpha=0.0") +
            win(4, "org.night", display = 1) + win(5, "org.night", size = "fillxwrap") + app
        val s = ScreenDiag.summary(quiet)
        assertEquals(emptyList<String>(), s.warnings)
        assertTrue(s.text, "com.seres.avm (штатное): окно #1" in s.text)
        assertTrue(s.text, s.text.startsWith("Чужих полноэкранных окон нет, слоя EvoDeck нет"))
        // Высота по содержимому, но по координатам окно во весь экран.
        assertEquals(1, ScreenDiag.summary(win(5, "org.night", size = "fillxwrap", frame = "[0,0][1920,1080]") + app).warnings.size)
    }

    @Test
    fun ownLayersAndDarkScreen() {
        val own = win(0, "EvoDeck/dim-off", size = "wrapxwrap") + win(1, "EvoDeck/dim", extra = " alpha=0.85") +
            win(2, "EvoDeck/cluster/rpm", size = "82x60", display = 1) +
            win(3, "${ScreenDiag.PKG}/${ScreenDiag.PKG}.core.fullscreen.BarsRefreshActivity", type = "BASE_APPLICATION") +
            win(4, "TopCarSystemBar", size = "fillx100", type = "2041", extra = " alpha=0.15")
        val s = ScreenDiag.summary(own)
        assertTrue(s.text, s.text.startsWith("Чужих полноэкранных окон нет, экран затемняет сам EvoDeck"))
        assertTrue(s.text, "слой затемнения EvoDeck: ЕСТЬ, 85 %" in s.text)
        assertTrue(s.text, "кнопка выхода: ЕСТЬ; BarsRefreshActivity: ЕСТЬ" in s.text)
        assertTrue(s.text, "верхняя alpha=0.15, нижняя ?" in s.text)

        val dark = ScreenDiag.summary("mWakefulness=Asleep\nmScreenState=OFF\nmScreenBrightness=0.035433073\n$own").warnings
        assertEquals(listOf("экран выключен (mScreenState не ON, mWakefulness=Asleep)", "подсветка на минимуме: 0.035 (≈10/255)"), dark)
    }

    // ------------------------------------------------------------ пакет и журнал

    @Test
    fun summaryGoesToFileHeadAndJournal() {
        ScreenDiag.own = { throw IllegalStateException("нет настроек") }
        val f = DiagBundle.writeText(tmp.root, "evodeck-diag-1.txt", real, emptyList(), "dev-x")
        val text = f.readText()
        assertTrue(text, text.startsWith("${ScreenDiag.TITLE}\nВНИМАНИЕ: поверх экрана чужое полноэкранное окно: $thirdParty"))
        assertTrue("сырые разделы на месте", text.endsWith(real) && "EvoDeck по настройкам: неизвестно" in text)
        val log = Journal.dump()
        assertTrue(log, "Диагностика экрана: окон 27; чужие на весь экран: $thirdParty" in log && "ВНИМАНИЕ: поверх экрана" in log)

        Journal.clear()
        assertEquals("готовый файл второй раз не разбираем", text, ScreenDiag.head("evodeck-diag-1.txt", text))
        for (n in listOf("journal.log", "learned-session.txt")) assertEquals(real, ScreenDiag.head(n, real))
        assertEquals("нет раздела окон", "x", ScreenDiag.head("evodeck-diag-1.txt", "x"))
        assertFalse("ВНИМАНИЕ" in Journal.dump())
    }

    /** Только чтение: ни закрыть чужую программу, ни следить за ней. */
    @Test
    fun onlyReads() {
        val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
            .resolve("com/evolute/evodeck/core/ScreenDiag.kt").readText()
        for (w in listOf("force-stop", "kill", "Adb", "Applier", "thread(", "Timer", "postDelayed")) assertFalse(w, src.contains(w))
        val cmd = DeviceDiag.extras("s").first { it.name == "device-windows-s.txt" }.cmd
        for (w in listOf("force-stop", "input ", "settings put", "am ", "> /")) assertFalse(w, cmd.contains(w))
    }
}
