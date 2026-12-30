package com.evolute.evodeck.core

import kotlin.math.roundToInt

/**
 * «Чёрный экран»: по `dumpsys window windows`/`display`/`power` — чьё окно лежит поверх экрана, какая подсветка и что
 * показывает сам EvoDeck. Только чтение: чужие окна не закрываем. Без Android; как читать — docs/DEVICE-CHECKLIST.md.
 *
 * Разбирает и полный вывод, и отфильтрованный `grep`: чего в тексте нет, то «неизвестно», а не «нет».
 */
object ScreenDiag {

    const val PKG = "com.evolute.evodeck"
    const val TITLE = "=== экран: сводка"

    /**
     * Доступ «поверх других окон» и затемнение по настройкам EvoDeck, подсветка панели у штатного адаптера; задаёт
     * EvoApplication. null — не прочитано; [panelRaw] — ответы адаптера, по ним видно почему. Подсветки в `dumpsys` нет: `mScreenBrightness` на F515 остаётся прежним и при нуле на панели.
     */
    data class Own(val overlayAllowed: Boolean, val dimPercent: Int, val panelPercent: Int? = null, val panelOn: Boolean? = null, val panelRaw: String? = null)

    /** Снимок экрана: средняя яркость середины и полос, 0..100. */
    data class Shot(val mid: Int, val bars: Int)

    @Volatile
    var own: () -> Own? = { null }

    /** Размер, если в выводе нет ни одного полноэкранного окна с координатами: ГУ F515. */
    private const val SCREEN_W = 1920
    private const val SCREEN_H = 1080
    /** Доля стороны, с которой окно считаем полноэкранным, и доля площади, с которой — крупным. */
    private const val FULL_SIDE = 0.9
    private const val LARGE_AREA = 0.25
    /** Ниже этой альфы окно не разглядеть. */
    private const val MIN_ALPHA = 0.05f
    /** Подсветка, при которой экран выглядит погасшим: у F515 минимум 0.035. */
    private const val DARK_BACKLIGHT = 0.04f
    /** Подсветка панели, %, при которой днём экран кажется погасшим: 0…5 — нижние ступени таблицы яркости F515. */
    private const val DARK_PANEL = 5
    /** Снимок темнее — на нём почти ничего нет. Обычный тёмный экран EvoDeck — 6. */
    private const val DARK_SHOT = 2
    /** Высота полос сверху и снизу на снимке высотой [SCREEN_H]. */
    private const val BAR_H = 100
    private const val LIST_MAX = 12

    /** Окна, которые приложение показывает поверх чужих; номера — тем же типам, когда имени в выводе нет. */
    private val OVERLAYS = mapOf(
        "2002" to "PHONE", "2003" to "SYSTEM_ALERT", "2005" to "TOAST", "2006" to "SYSTEM_OVERLAY", "2007" to "PRIORITY_PHONE",
        "2010" to "SYSTEM_ERROR", "2032" to "ACCESSIBILITY_OVERLAY", "2038" to "APPLICATION_OVERLAY"
    )

    private val SYSTEM = listOf("android", "com.android.", "com.seres.", "com.ts.", "com.huawei.", "com.core.system")

    data class Rect(val l: Int, val t: Int, val r: Int, val b: Int) {
        val w get() = r - l
        val h get() = b - t
    }

    /** Окно; null — в выводе этого не было. [w]/[h] — как в `mAttrs`: `fill`, `wrap` или число. */
    data class Win(
        val index: Int, val title: String, val pkg: String?, val type: String, val w: String, val h: String,
        val fmt: String, val flags: String, val alpha: Float, val visible: Boolean?, val frame: Rect?, val mainDisplay: Boolean
    ) {
        val overlay get() = type in OVERLAYS.values
        val ours get() = pkg == PKG
        val system get() = pkg != null && SYSTEM.any { pkg == it || pkg.startsWith(it) }
    }

    data class Light(val on: Boolean?, val wake: String?, val level: Float?, val lastUser: Float?, val auto: Boolean?, val reason: String?)

    // ------------------------------------------------------------ разбор

    private val HEAD = Regex("""^\s*Window #(\d+) Window\{[0-9a-f]+ (.*)\}:?\s*$""")
    private val SECTION = Regex("""^\s*=====?""")
    private val SIZE = Regex("""\((fill|match_parent|wrap|wrap_content|-?\d+)x(fill|match_parent|wrap|wrap_content|-?\d+)\)""", RegexOption.IGNORE_CASE)
    private val COMPONENT = Regex("""^[a-zA-Z]\w*(\.\w+)+(/\S*)?$""")
    private val RECT = Regex("""(?:\bmFrame=| frame=)\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")

    private fun word(text: String, key: String): String? =
        Regex("""(?:^|[\s{])${Regex.escape(key)}=([^\s}]+)""").find(text)?.groupValues?.get(1)

    private fun side(s: String): String = when (s.lowercase()) {
        "fill", "match_parent", "-1" -> "fill"
        "wrap", "wrap_content", "-2" -> "wrap"
        else -> s
    }

    /** Окна в порядке вывода, сверху вниз. Обрезанный последний блок остаётся с неизвестными полями. */
    fun windows(text: String): List<Win> {
        val out = ArrayList<Win>()
        var head: MatchResult? = null
        val body = ArrayList<String>()
        // Обои — нижнее окно экрана: всё, что после них, лежит на другом (приборка). Нужно, только если нет mDisplayId.
        var below = false
        fun flush() {
            head?.let { h -> window(h, body, below)?.let { out += it; if (it.type == "WALLPAPER") below = true } }
            head = null
            body.clear()
        }
        for (line in text.lineSequence()) {
            val h = HEAD.find(line)
            when {
                h != null -> { flush(); head = h }
                SECTION.containsMatchIn(line) -> flush()
                head != null -> body += line.trim()
            }
        }
        flush()
        return out
    }

    private fun window(head: MatchResult, body: List<String>, below: Boolean): Win? {
        val index = head.groupValues[1].toIntOrNull() ?: return null
        val title = head.groupValues[2].replace(Regex("^u\\d+ "), "").removeSuffix(" EXITING").replace(Regex(" paused=\\w+$"), "").trim()
        val at = body.indexOfFirst { "mAttrs=" in it }
        val attrs = body.getOrNull(at).orEmpty()
        val all = body.joinToString("\n")
        val size = SIZE.find(attrs)
        val rawType = word(attrs, "ty").orEmpty().removePrefix("TYPE_")
        // Флаги в Android 11 — отдельной строкой сразу под mAttrs, раньше — в ней же.
        val flags = body.drop(maxOf(at, 0)).firstNotNullOfOrNull { Regex("""(?:^|[\s{])fl=([^}]*)""").find(it) }
            ?.groupValues?.get(1)?.replace(Regex(" [a-z]+=.*"), "")?.trim().orEmpty()
        // Скрывает любое «нет»; для «видно» хватает одного «да».
        val signs = listOfNotNull(
            word(all, "isOnScreen")?.toBooleanStrictOrNull(),
            word(all, "isReadyForDisplay()")?.toBooleanStrictOrNull(),
            word(all, "mHasSurface")?.toBooleanStrictOrNull(),
            word(all, "mViewVisibility")?.let { it == "0x0" },
            word(all, "mShownAlpha")?.toFloatOrNull()?.let { it > 0f }
        )
        val display = word(all, "mDisplayId")?.toIntOrNull()
        return Win(
            index = index,
            title = title,
            pkg = word(all, "package") ?: when {
                title.startsWith("EvoDeck/") -> PKG
                COMPONENT.matches(title) -> title.substringBefore('/')
                else -> null
            },
            type = OVERLAYS[rawType] ?: rawType,
            w = size?.groupValues?.get(1)?.let(::side).orEmpty(),
            h = size?.groupValues?.get(2)?.let(::side).orEmpty(),
            fmt = word(attrs, "fmt").orEmpty(),
            flags = flags,
            alpha = word(attrs, "alpha")?.toFloatOrNull() ?: 1f,
            visible = if (signs.isEmpty()) null else signs.all { it },
            frame = RECT.find(all)?.destructured?.let { (l, t, r, b) -> Rect(l.toInt(), t.toInt(), r.toInt(), b.toInt()) },
            mainDisplay = if (display != null) display == 0 else !below
        )
    }

    /** Последнее `ключ=значение` или `ключ: значение`, начинающее строку: `mScreenBrightnessDefault` — другой ключ. */
    private fun value(text: String, vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
        Regex("""(?m)^\s*${Regex.escape(k)}(?:=|: )(\S+)\s*$""").findAll(text).lastOrNull()?.groupValues?.get(1)
    }

    /** Доля 0..1; до Android 11 — целое 0..255. NaN и отрицательное — «не задано». */
    private fun level(s: String?): Float? =
        s?.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f }?.let { if (it > 1f || "." !in s && it == 1f) (it / 255f).coerceAtMost(1f) else it }

    fun light(text: String): Light = Light(
        on = value(text, "mScreenState", "mState")?.let { it == "ON" || it == "VR" },
        wake = value(text, "mWakefulness"),
        level = level(value(text, "mScreenBrightness", "mCurrentScreenBrightness")) ?: level(value(text, "mBrightness")),
        lastUser = level(value(text, "mLastUserSetScreenBrightnessFloat", "mLastUserSetScreenBrightness")),
        auto = value(text, "mScreenBrightnessModeSetting")?.let { it == "1" },
        reason = value(text, "mBrightnessReason")
    )

    // ------------------------------------------------------------ снимок экрана

    /** Яркость снимка: [argb] — построчно, уменьшенный снимок тоже годится. null — пустой. */
    fun shot(argb: IntArray, w: Int, h: Int): Shot? {
        if (w <= 0 || h <= 0 || argb.size < w * h) return null
        val bar = (h * BAR_H / SCREEN_H).coerceIn(0, h / 3)
        var mid = 0.0
        var bars = 0.0
        for (y in 0 until h) for (x in 0 until w) {
            val p = argb[y * w + x]
            val l = 0.299 * (p shr 16 and 0xff) + 0.587 * (p shr 8 and 0xff) + 0.114 * (p and 0xff)
            if (y in bar until h - bar) mid += l else bars += l
        }
        fun percent(sum: Double, rows: Int) = if (rows == 0) 0 else (sum / (rows * w) / 2.55).roundToInt()
        return Shot(percent(mid, h - 2 * bar), percent(bars, 2 * bar))
    }

    /** Строка раздела `screenshot`; её же читает [summary]. */
    fun shotLine(s: Shot?, error: String? = null): String =
        if (s != null) "shot=ok mid=${s.mid} bars=${s.bars}" else "shot=fail ${error?.replace('\n', ' ')?.take(300) ?: "снимок пуст"}"

    private val SHOT_FAIL = Regex("""(?m)^shot=fail (.*)$""")
    private val SHOT = Regex("""(?m)^shot=ok mid=(\d+) bars=(\d+)\s*$""")

    // ------------------------------------------------------------ сводка

    /** [warnings] — строки для журнала, [text] — для файла (без заголовка). */
    data class Summary(val warnings: List<String>, val brief: String, val text: String)

    private class Screen(wins: List<Win>) {
        private val full = wins.firstOrNull { it.mainDisplay && it.w == "fill" && it.h == "fill" && (it.frame?.w ?: 0) > 0 }?.frame
        val w = full?.w ?: SCREEN_W
        val h = full?.h ?: SCREEN_H

        /** Доля стороны; null — размер по содержимому, а координат в выводе нет. */
        private fun part(spec: String, px: Int?, of: Int): Double? = when {
            px != null && px > 0 -> px.toDouble() / of
            spec == "fill" -> 1.0
            else -> spec.toIntOrNull()?.let { it.toDouble() / of }
        }

        fun full(x: Win): Boolean = (part(x.w, x.frame?.w, w) ?: 0.0) >= FULL_SIDE && (part(x.h, x.frame?.h, h) ?: 0.0) >= FULL_SIDE
        fun large(x: Win): Boolean = (part(x.w, x.frame?.w, w) ?: 0.0) * (part(x.h, x.frame?.h, h) ?: 0.0) >= LARGE_AREA
    }

    fun summary(text: String, own: Own? = null): Summary {
        val wins = windows(text)
        val light = light(text)
        val screen = Screen(wins)
        val over = wins.filter { it.overlay && !it.ours }
        val big = over.filter { screen.full(it) || screen.large(it) }
        val dim = wins.lastOrNull { it.title == "EvoDeck/dim" }
        val shownDim = dim?.takeIf { it.visible != false && it.alpha >= MIN_ALPHA }
        val foreign = big.filter { it.mainDisplay && it.visible == true && !it.system && it.alpha >= MIN_ALPHA && screen.full(it) }
        // Нижние окна — программа и обои; не дошли до них — вывод оборван.
        val cut = wins.isNotEmpty() && wins.none { it.type == "BASE_APPLICATION" || it.type == "WALLPAPER" }

        val top = wins.firstOrNull { it.mainDisplay && it.visible == true && it.type in APPS && screen.full(it) }
        val shot = SHOT.findAll(text).lastOrNull()?.destructured?.let { (m, b) -> Shot(m.toInt(), b.toInt()) }
        val panel = own?.panelPercent
        val panelOff = own?.panelOn == false

        val warn = ArrayList<String>()
        if (light.on == false || light.wake != null && light.wake != "Awake") {
            warn += "экран выключен (mScreenState ${if (light.on == false) "не ON" else "ON"}, mWakefulness=${light.wake ?: "?"})"
        }
        // Спящему ГУ подсветка и не нужна: об этом уже сказано строкой выше.
        if (panelOff && warn.isEmpty()) warn += "подсветка панели ВЫКЛЮЧЕНА, хотя Android считает экран включённым: гасит штатная служба питания, не окно"
        if (!panelOff && panel != null && panel <= DARK_PANEL) warn += "подсветка панели почти на минимуме: $panel %, " +
            if (light.auto == true) "уровень выбирает штатная автояркость" else "уровень задан вручную: ползунком EvoDeck или штатных настроек"
        // Значение Android — только когда настоящего нет, и за подсветку его не выдаём.
        if (panel == null && light.level != null && light.level <= DARK_BACKLIGHT) warn += "яркость Android на минимуме: ${level(light.level)}. " +
            "Подсветка панели не прочитана, а на F515 это другое значение"
        if (shot != null && shot.mid <= DARK_SHOT && shownDim == null && foreign.isEmpty()) warn += "снимок экрана почти чёрный (${shot.mid} %): " +
            "темно рисует программа на экране" + (top?.let { " — ${activity(it)}" } ?: "")
        for ((who, list) in foreign.groupBy { who(it) }) warn += "поверх экрана чужое полноэкранное окно: $who, " +
            list.joinToString("; ") { look(it) } + ". Закройте эту программу и сравните: затемняет ли окно, из списка не видно"

        val dimLine = when {
            wins.isEmpty() -> "неизвестно, список окон не прочитан"
            shownDim != null -> "ЕСТЬ, ${(shownDim.alpha * 100).roundToInt()} %" + if (shownDim.visible == null) " (видимость неизвестна)" else ""
            dim != null -> "окно есть, но не показано"
            cut -> "в обрезанном списке не найден"
            else -> "нет"
        }
        val lines = ArrayList<String>()
        warn.forEach { lines += "ВНИМАНИЕ: $it" }
        if (warn.isEmpty()) lines += when {
            wins.isEmpty() -> "Список окон пуст или не прочитан: о чужих окнах сказать нечего"
            cut -> "Список окон обрезан: чужих полноэкранных окон в прочитанной части нет"
            shownDim != null -> "Чужих полноэкранных окон нет, экран затемняет сам EvoDeck"
            else -> "Чужих полноэкранных окон нет, слоя EvoDeck нет"
        }
        lines += "экран: ${when (light.on) { true -> "включён"; false -> "выключен"; null -> "?" }}, mWakefulness=${light.wake ?: "?"}"
        lines += "на экране: " + (top?.let(::activity) ?: if (wins.isEmpty()) "?" else "не определено")
        lines += "подсветка панели (штатный адаптер): " + when {
            panel == null -> if (panelOff) "ВЫКЛЮЧЕНА, уровень не прочитан" else "не прочитана"
            else -> "$panel %, " + when (own.panelOn) { true -> "включена"; false -> "ВЫКЛЮЧЕНА"; null -> "включена ли — не прочитано" }
        }
        own?.panelRaw?.let { lines += "  ответы адаптера: $it" }
        lines += "снимок экрана: " + (shot?.let { "середина ${it.mid} %, полосы ${it.bars} % яркости" }
            ?: SHOT_FAIL.findAll(text).lastOrNull()?.let { "НЕ СНЯТ — ${it.groupValues[1].trim()}" } ?: "нет данных")
        lines += "яркость Android (на F515 панелью не управляет): ${level(light.level)}; последняя пользовательская ${light.lastUser ?: "?"}; режим " +
            "${when (light.auto) { true -> "авто"; false -> "ручной"; null -> "?" }}; причина ${light.reason ?: "?"}"
        lines += "слой затемнения EvoDeck: $dimLine"
        lines += "BarsRefreshActivity: " + state(wins, "BarsRefreshActivity")
        lines += "полосы (затемнение полос меняет их alpha): верхняя ${bar(wins, "TopCarSystemBar")}, нижняя ${bar(wins, "BottomCarSystemBar")}"
        lines += "EvoDeck по настройкам: " + (own?.let {
            "доступ «поверх других окон» ${if (it.overlayAllowed) "есть" else "НЕТ"}, затемнение ${if (it.dimPercent > 0) "${it.dimPercent} %" else "выкл"}"
        } ?: "неизвестно")
        lines += "чужие крупные окна поверх программ (${big.size}), всего чужих поверх: ${over.size}, окон: ${wins.size}" + if (cut) " — список обрезан" else ""
        big.sortedByDescending { it.visible == true }.take(LIST_MAX).forEach {
            lines += "  ${who(it)}${if (it.system) " (штатное)" else ""}: ${look(it)}" + when (it.visible) { true -> ""; false -> ", не показано"; null -> ", видимость неизвестна" } +
                if (it.mainDisplay) "" else ", другой экран"
        }
        if (warn.isEmpty() && wins.isNotEmpty() && !cut && shownDim == null) lines += "вывод: " + verdict(panel, own?.panelOn, shot)
        val brief = "окон ${wins.size}; чужие на весь экран: ${foreign.map { who(it) }.distinct().joinToString(", ").ifEmpty { if (wins.isEmpty()) "?" else "нет" }}; " +
            "слой EvoDeck: $dimLine; подсветка панели ${if (panelOff) "ВЫКЛ" else panel?.let { "$it %" } ?: "?"}, Android ${level(light.level)}; " +
            "снимок ${shot?.let { "${it.mid} %" } ?: "?"}"
        return Summary(warn, brief, lines.joinToString("\n"))
    }

    private val APPS = setOf("BASE_APPLICATION", "APPLICATION")

    /** `пакет/полное.имя.Activity` → `пакет/Activity`; своё помечаем. */
    private fun activity(w: Win): String =
        (w.pkg?.take(80)?.let { p -> p + if ('/' in w.title) "/" + w.title.substringAfterLast('.').take(60) else "" } ?: who(w)) + if (w.ours) " (сам EvoDeck)" else ""

    /** Предупреждений нет: что исключено и что смотреть дальше. Непрочитанное исключённым не называем. */
    private fun verdict(panel: Int?, on: Boolean?, shot: Shot?): String = "окна экран не закрывают, слоя EvoDeck нет" +
        (if (panel != null) ", подсветка панели $panel %" + (if (on == null) ", включена ли она — не прочитано" else "") else "; подсветка панели не прочитана — исключить её нельзя, смотреть раздел backlight") + ". " +
        when {
            shot == null -> "Снимка нет: по нему видно, темно рисует программа или темнеет сама панель"
            panel == null || on == null -> "На снимке картинка есть: если глазами темно, дело в подсветке или самой панели"
            else -> "На снимке картинка есть: если глазами темно, дело в самой панели или её питании, не в EvoDeck"
        }

    /** Пакет, а без него — заголовок: его пишет чужая программа, поэтому длинные числа и адреса скрываем. */
    private fun who(w: Win): String = w.pkg?.take(80) ?: ("пакет неизвестен, заголовок «" +
        w.title.replace(Regex("""\S+@\S+"""), "…").replace(Regex("""\+?\d[\d ()-]{5,}\d"""), "…").take(40) + "»")

    private fun look(w: Win): String = "окно #${w.index} ${w.type} ${w.w}x${w.h}" + (w.frame?.let { " (${it.w}x${it.h})" } ?: "") +
        " fmt=${w.fmt.ifEmpty { "?" }} alpha=${w.alpha}" +
        when { w.flags.isEmpty() -> ""; "NOT_TOUCHABLE" in w.flags -> ", касания пропускает"; "NOT_" in w.flags -> ", касания принимает"; else -> ", fl=${w.flags.take(60)}" }

    private fun state(wins: List<Win>, name: String): String {
        val w = wins.firstOrNull { it.title == name || it.title.endsWith(".$name") } ?: return if (wins.isEmpty()) "?" else "нет"
        return when (w.visible) { true -> "ЕСТЬ"; false -> "окно есть, но не показано"; null -> "окно есть" }
    }

    private fun bar(wins: List<Win>, name: String): String = wins.firstOrNull { it.title == name }
        ?.let { "alpha=${it.alpha}" + if (it.visible == false) " (не показана)" else "" } ?: "?"

    /** Доля и шкала 0..255 так, как её округляет Android 11 (`BrightnessSynchronizer`). */
    private fun level(v: Float?): String = v?.let { "%.3f".format(java.util.Locale.US, it) + " (≈${(it * 254 + 1).roundToInt().coerceAtMost(255)}/255)" } ?: "?"

    // ------------------------------------------------------------ вставка в пакеты

    /** Сводка перед сырым выводом; итог и предупреждения — в журнал. Ошибка разбора пакет не портит. */
    fun report(raw: String): String = runCatching {
        val s = summary(raw, runCatching { own() }.getOrNull())
        Journal.line("Диагностика экрана: ${s.brief}")
        s.warnings.forEach { Journal.line("ВНИМАНИЕ: $it") }
        "$TITLE\n${s.text}\n"
    }.getOrElse { "$TITLE\n(не разобрано: ${it.javaClass.simpleName})\n" }

    /** «Диагностика (bundle)»: сводка — первой, до сырых разделов. Остальные файлы и уже готовый текст не меняются. */
    fun head(name: String, text: String): String =
        if (name.startsWith("evodeck-diag-") && "===== windows =====" in text && !text.startsWith(TITLE)) report(text) + text else text
}
