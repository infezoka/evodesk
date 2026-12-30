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

/** Сводка «чёрного экрана» на синтетической фикстуре с чужим окном и на неполном выводе. */
class ScreenDiagTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun res(name: String) = listOf(File("src/test/resources/diag"), File("app/src/test/resources/diag"))
        .map { File(it, name) }.first { it.isFile }.readText()

    private val real = res("black-screen.txt")
    /** Синтетический вывод: окон, закрывающих экран, нет, `mScreenBrightness` обычный. */
    private val clean = res("normal-windows.txt")
    /** Синтетический вывод: слой EvoDeck 60 % и ручная яркость Android. */
    private val dimmed = res("dim-60-windows.txt")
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
        assertEquals("com.example.launcher", w[15].pkg)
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
            "на экране: com.evolute.evodeck/DashboardActivity (сам EvoDeck)",
            "подсветка панели (штатный адаптер): не прочитана",
            "снимок экрана: нет данных",
            "яркость Android (на F515 панелью не управляет): 0.398 (≈102/255); последняя пользовательская 0.0; режим авто; причина manual",
            "слой затемнения EvoDeck: нет",
            "BarsRefreshActivity: нет",
            "полосы (затемнение полос меняет их alpha): верхняя alpha=1.0, нижняя alpha=1.0",
            "EvoDeck по настройкам: доступ «поверх других окон» есть, затемнение выкл",
            "  пакет неизвестен, заголовок «ClusterTurnGlow»: окно #22 APPLICATION_OVERLAY fillxfill fmt=TRANSLUCENT alpha=0.72, не показано, другой экран"
        )) assertTrue("$line\n---\n${s.text}", line in s.text.lines())
        assertEquals("окон 27; чужие на весь экран: $thirdParty; слой EvoDeck: нет; подсветка панели ?, Android 0.398 (≈102/255); снимок ?", s.brief)
    }

    // ------------------------------------------------------------ окна ни при чём: подсветка панели и снимок

    private fun own(percent: Int?, on: Boolean?, raw: String? = null) =
        ScreenDiag.Own(overlayAllowed = true, dimPercent = 0, panelPercent = percent, panelOn = on, panelRaw = raw)

    private fun withShot(mid: Int, bars: Int = 4) = "\n===== screenshot =====\n${ScreenDiag.shotLine(ScreenDiag.Shot(mid, bars))}\n$clean"

    /** Тот самый пакет: раньше сводка кончалась на «окон нет» и обычной яркости Android, будто подсветка проверена. */
    @Test
    fun cleanWindowsDoNotClearBacklight() {
        val s = ScreenDiag.summary(clean, own(null, null))
        assertEquals(emptyList<String>(), s.warnings)
        assertEquals((0..20).toList(), ScreenDiag.windows(clean).map { it.index })
        for (line in listOf(
            "Чужих полноэкранных окон нет, слоя EvoDeck нет",
            "экран: включён, mWakefulness=Awake",
            "на экране: com.evolute.evodeck/DashboardActivity (сам EvoDeck)",
            "подсветка панели (штатный адаптер): не прочитана",
            "слой затемнения EvoDeck: нет",
            "вывод: окна экран не закрывают, слоя EvoDeck нет; подсветка панели не прочитана — исключить её нельзя, " +
                "смотреть раздел backlight. Снимка нет: по нему видно, темно рисует программа или темнеет сама панель"
        )) assertTrue("$line\n---\n${s.text}", line in s.text.lines())
        assertTrue("скрытое окно поверх программ — не подозреваемый", "com.example.overlay" !in s.text)
        assertEquals("окон 21; чужие на весь экран: нет; слой EvoDeck: нет; подсветка панели ?, Android 0.398 (≈102/255); снимок ?", s.brief)
    }

    /** Второй пакет той же машины, 22:45:56: EvoDeck открыли заново, остальное — как в первом. */
    @Test
    fun secondBundleTellsTheSame() {
        val second = res("normal-windows-2.txt")
        val a = ScreenDiag.summary(clean, own(null, null))
        val b = ScreenDiag.summary(second, own(null, null))
        assertEquals((0..22).toList(), ScreenDiag.windows(second).map { it.index })
        assertEquals(emptyList<String>(), b.warnings)
        assertEquals(a.text.replace("окон: 21", "окон: 23"), b.text)
        assertTrue(b.text, "на экране: com.evolute.evodeck/DashboardActivity (сам EvoDeck)" in b.text)
        val hidden = ScreenDiag.windows(second).filter { it.ours && it.type == "BASE_APPLICATION" && it.visible == false }.map { it.title.substringAfterLast('.') }
        assertEquals("прежние экраны EvoDeck скрыты", listOf("HomeActivity", "DashboardActivity"), hidden)
        assertTrue("ни одного слоя затемнения", ScreenDiag.windows(second).none { it.title == "EvoDeck/dim" })
    }

    /** Подсветка погашена или на нуле, а `dumpsys` по-прежнему показывает экран включённым и 0.398. */
    @Test
    fun panelBacklightIsReportedApartFromAndroid() {
        val off = ScreenDiag.summary(clean, own(45, false))
        assertEquals(1, off.warnings.size)
        assertTrue(off.text, off.text.startsWith("ВНИМАНИЕ: подсветка панели ВЫКЛЮЧЕНА, хотя Android считает экран включённым"))
        assertTrue(off.text, "подсветка панели (штатный адаптер): 45 %, ВЫКЛЮЧЕНА" in off.text && "вывод:" !in off.text)
        assertTrue(off.brief, "подсветка панели ВЫКЛ" in off.brief)

        assertEquals(listOf("подсветка панели почти на минимуме: 0 %, уровень выбирает штатная автояркость"),
            ScreenDiag.summary(clean, own(0, true)).warnings)
        assertEquals(listOf("подсветка панели почти на минимуме: 5 %, уровень задан вручную: ползунком EvoDeck или штатных настроек"),
            ScreenDiag.summary(clean.replace("mScreenBrightnessModeSetting=1", "mScreenBrightnessModeSetting=0"), own(5, true)).warnings)

        // Настоящий уровень известен — минимум у Android ничего не значит.
        val low = clean.replace("mScreenBrightness=0.39763778", "mScreenBrightness=0.035433073")
        assertEquals(emptyList<String>(), ScreenDiag.summary(low, own(60, true)).warnings)
        assertEquals(listOf("яркость Android на минимуме: 0.035 (≈10/255). Подсветка панели не прочитана, а на F515 это другое значение"),
            ScreenDiag.summary(low, own(null, null)).warnings)
        // ГУ спит: погашенная подсветка — следствие, а не вторая причина.
        val asleep = clean.replace("mWakefulness=Awake", "mWakefulness=Asleep").replace("mScreenState=ON", "mScreenState=OFF")
        assertEquals(listOf("экран выключен (mScreenState не ON, mWakefulness=Asleep)"), ScreenDiag.summary(asleep, own(45, false)).warnings)
    }

    /** Адаптер ответил не всё: непрочитанное так и названо, значение Android на его место не встаёт. */
    @Test
    fun unreadPanelIsNamedUnread() {
        val raw = "ID_SETTING_LIGHT_IVI=0, ID_DISPLAY_BRT=-1, ID_DISPLAY_SWITCH=0"
        val none = ScreenDiag.summary(withShot(6), own(null, null, raw))
        assertEquals(emptyList<String>(), none.warnings)
        assertTrue(none.text, "подсветка панели (штатный адаптер): не прочитана\n  ответы адаптера: $raw\n" in none.text)
        assertTrue(none.text, "подсветка панели не прочитана — исключить её нельзя" in none.text)
        assertTrue(none.brief, "подсветка панели ?, Android 0.398" in none.brief)

        val half = ScreenDiag.summary(withShot(6), own(45, null))
        assertTrue(half.text, "подсветка панели (штатный адаптер): 45 %, включена ли — не прочитано" in half.text)
        assertTrue(half.text, "подсветка панели 45 %, включена ли она — не прочитано. На снимке картинка есть: если глазами темно, дело в подсветке или самой панели" in half.text)
        assertTrue("ВЫКЛЮЧЕНА, уровень не прочитан" in ScreenDiag.summary(clean, own(null, false)).text)
    }

    /** Настоящая пара с одной машины: на панели 0 %, а Android показывает 0.177; сверху ещё и слой EvoDeck. */
    @Test
    fun dimmedCarShowsBothReasons() {
        val s = ScreenDiag.summary(dimmed, ScreenDiag.Own(overlayAllowed = true, dimPercent = 60, panelPercent = 0, panelOn = true))
        assertEquals(listOf("подсветка панели почти на минимуме: 0 %, уровень задан вручную: ползунком EvoDeck или штатных настроек"), s.warnings)
        for (line in listOf(
            "подсветка панели (штатный адаптер): 0 %, включена",
            "яркость Android (на F515 панелью не управляет): 0.177 (≈46/255); последняя пользовательская 0.0; режим ручной; причина manual",
            "слой затемнения EvoDeck: ЕСТЬ, 60 %",
            "полосы (затемнение полос меняет их alpha): верхняя alpha=0.4, нижняя alpha=0.4"
        )) assertTrue("$line\n---\n${s.text}", line in s.text.lines())
        // 1.137 и раньше: по одному Android причина не видна.
        assertEquals(emptyList<String>(), ScreenDiag.summary(dimmed).warnings)
    }

    /** Снимок отделяет «темно нарисовано» от «темно светит». */
    @Test
    fun screenshotTellsPictureFromPanel() {
        val black = ScreenDiag.summary(withShot(0), own(60, true))
        assertEquals(listOf("снимок экрана почти чёрный (0 %): темно рисует программа на экране — com.evolute.evodeck/DashboardActivity (сам EvoDeck)"), black.warnings)

        val fine = ScreenDiag.summary(withShot(6), own(60, true))
        assertEquals("обычный тёмный экран EvoDeck", emptyList<String>(), fine.warnings)
        assertTrue(fine.text, "снимок экрана: середина 6 %, полосы 4 % яркости" in fine.text)
        assertTrue(fine.text, "подсветка панели 60 %. На снимке картинка есть: если глазами темно, дело в самой панели или её питании, не в EvoDeck" in fine.text)
        assertTrue("дело в подсветке или самой панели" in ScreenDiag.summary(withShot(6)).text)

        val failed = "\n===== screenshot =====\n${ScreenDiag.shotLine(null, "adb gone")}\n$clean"
        assertTrue("shot=fail adb gone" in failed && "снимок экрана: НЕ СНЯТ — adb gone" in ScreenDiag.summary(failed).text)
        assertTrue("снимок ?" in ScreenDiag.summary(failed).brief)
        // Чёрный снимок под нашим слоем или чужим окном программе не приписываем.
        assertEquals(emptyList<String>(), ScreenDiag.summary(win(0, "EvoDeck/dim", extra = " alpha=0.9") + app + "\nshot=ok mid=1 bars=9\n").warnings)
        assertEquals(1, ScreenDiag.summary("shot=ok mid=1 bars=9\n$real").warnings.size)
    }

    @Test
    fun shotSplitsBarsAndMiddle() {
        val w = 24
        val h = 108
        val white = 0xffffffff.toInt()
        val black = 0xff000000.toInt()
        assertEquals(ScreenDiag.Shot(0, 100), ScreenDiag.shot(IntArray(w * h) { if (it / w < 10 || it / w >= 98) white else black }, w, h))
        assertEquals(ScreenDiag.Shot(100, 0), ScreenDiag.shot(IntArray(w * h) { if (it / w < 10 || it / w >= 98) black else white }, w, h))
        assertEquals(ScreenDiag.Shot(50, 50), ScreenDiag.shot(IntArray(w * h) { 0xff808080.toInt() }, w, h))
        assertNull(ScreenDiag.shot(IntArray(3), 2, 2))
        assertNull(ScreenDiag.shot(IntArray(0), 0, 0))
    }

    // ------------------------------------------------------------ пустой и усечённый вывод

    @Test
    fun emptyOutputIsNotAVerdict() {
        for (t in listOf("", "\n===== power =====\nerr timeout\n\n===== windows =====\n\n", "Can't find service: window")) {
            val s = ScreenDiag.summary(t)
            assertTrue(s.warnings.isEmpty())
            assertTrue(s.text, s.text.startsWith("Список окон пуст или не прочитан"))
            assertTrue(s.text, "слой затемнения EvoDeck: неизвестно, список окон не прочитан" in s.text)
            assertTrue(s.text, "панелью не управляет): ?; последняя пользовательская ?; режим ?" in s.text && "вывод:" !in s.text)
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
        assertTrue(s.text, "управляет): 0.200" in s.text && "режим ручной" in s.text)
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
        val own = win(1, "EvoDeck/dim", extra = " alpha=0.85") +
            win(2, "EvoDeck/cluster/rpm", size = "82x60", display = 1) +
            win(3, "${ScreenDiag.PKG}/${ScreenDiag.PKG}.core.fullscreen.BarsRefreshActivity", type = "BASE_APPLICATION") +
            win(4, "TopCarSystemBar", size = "fillx100", type = "2041", extra = " alpha=0.15")
        val s = ScreenDiag.summary(own)
        assertTrue(s.text, s.text.startsWith("Чужих полноэкранных окон нет, экран затемняет сам EvoDeck"))
        assertTrue(s.text, "слой затемнения EvoDeck: ЕСТЬ, 85 %" in s.text)
        assertTrue(s.text, "BarsRefreshActivity: ЕСТЬ" in s.text)
        assertTrue(s.text, "верхняя alpha=0.15, нижняя ?" in s.text)

        val dark = ScreenDiag.summary("mWakefulness=Asleep\nmScreenState=OFF\nmScreenBrightness=0.035433073\n$own").warnings
        assertEquals(listOf("экран выключен (mScreenState не ON, mWakefulness=Asleep)", "яркость Android на минимуме: 0.035 (≈10/255). Подсветка панели не прочитана, а на F515 это другое значение"), dark)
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
        for (w in listOf("force-stop", "input ", "settings put", "am ", "> /")) assertFalse(w, cmd.contains(w) || DeviceDiag.backlightCmd().contains(w))
    }
}
