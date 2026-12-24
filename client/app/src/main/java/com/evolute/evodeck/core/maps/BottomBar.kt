package com.evolute.evodeck.core.maps

/**
 * Нижняя (`BottomCarSystemBar`) и верхняя (`TopCarSystemBar`) панели вендорной
 * SeresSystemUI + режим окна приложения. Чистая логика (без Android и без shell),
 * поэтому покрыта unit-тестами (`BottomBarTest`).
 *
 * Что выяснено разбором `SeresSystemUI.apk` (dex, 3 части; см.
 * `docs/FULLSCREEN.md`): панели — **самостоятельные окна** SystemUI
 * (`CarNavigationBar` → `BottomCarSystemBar`, `ty=NAVIGATION_BAR_PANEL`, и
 * `TopCarSystemBar`, `ty=2041`). Их видимость меняется только внутри SystemUI:
 * `CarNavigationBar.k()` (по `device_provisioned`) и
 * `CarNavigationBarController.h/i()` (панель прячется, пока показана клавиатура).
 * Ни broadcast-приёмника, ни Settings-ключа, ни `cmd statusbar`-команды, ни
 * binder-интерфейса для скрытия панели в SystemUI нет: `policy_control`
 * (`immersive.full`) применяется только к окнам приложений
 * (`SYSTEM_UI_FLAG_*`), а `NAVIGATION_BAR_PANEL` — чужое окно SystemUI.
 *
 * Поэтому «полный экран» (= скрыть панели) не обещается: объект честно измеряет
 * фактическое состояние панелей по `dumpsys window` и возвращает вердикт,
 * по которому вызывающий код либо рапортует успех, либо откатывается с ошибкой.
 */
object BottomBar {

    const val BOTTOM = "BottomCarSystemBar"
    const val TOP = "TopCarSystemBar"

    /** `am start --windowingMode 1` — обычный полноэкранный оконный режим. */
    const val WINDOW_FULLSCREEN = 1

    /** Две панели, которые нас интересуют. */
    val NAMES = listOf(BOTTOM, TOP)

    enum class Visibility { VISIBLE, HIDDEN, UNKNOWN }

    /** Состояние панелей: разобрано из `dumpsys window`. */
    data class Panels(val bottom: Visibility, val top: Visibility) {
        /** Хоть одна панель точно на экране. */
        val anyVisible: Boolean
            get() = bottom == Visibility.VISIBLE || top == Visibility.VISIBLE

        /**
         * `true` — обе панели точно скрыты, `false` — хоть одна видна, `null` — не
         * удалось определить (нет окна в дампе / другая прошивка). Смесь
         * «скрыта + неизвестно» — это не подтверждённое скрытие.
         */
        val hidden: Boolean?
            get() = when {
                anyVisible -> false
                bottom == Visibility.HIDDEN && top == Visibility.HIDDEN -> true
                else -> null
            }

        /** Имена панелей в указанном состоянии (для текста и лога). */
        fun names(state: Visibility): List<String> = listOfNotNull(
            BOTTOM.takeIf { bottom == state },
            TOP.takeIf { top == state }
        )
    }

    /**
     * Итог проверки: можно ли рапортовать успех и надо ли откатываться.
     * [failed] — `true`, когда фактическое состояние противоречит цели.
     */
    data class Verdict(val hidden: Boolean?, val text: String, val failed: Boolean)

    /**
     * Команда для проверки панелей. `grep -A` оставляет заголовок окна и его
     * `mViewVisibility`, а не мегабайт `dumpsys window` целиком.
     */
    fun probeCommand(): String =
        "dumpsys window windows 2>/dev/null | grep -aA14 -E '$BOTTOM|$TOP'"

    private val VIEW = Regex("""mViewVisibility=0x([0-9a-fA-F]+)""")
    private val MODE = Regex("""\bmode=([A-Za-z0-9_-]+)""")

    /**
     * Разбор вывода [probeCommand]. Блок панели начинается со строки, где
     * встречается её имя; `mViewVisibility` берём из первого такого поля в блоке.
     * `0x0` — VISIBLE, `0x4` — INVISIBLE, `0x8` — GONE; всё остальное — неизвестно.
     */
    fun parse(raw: String): Panels {
        var bottom: Visibility? = null
        var top: Visibility? = null
        var current: String? = null
        for (line in raw.lineSequence()) {
            // Новое окно: не приписывать его mViewVisibility предыдущей панели.
            if (line.contains("Window #") || line.startsWith("  Window{")) current = null
            when {
                line.contains(BOTTOM) -> current = BOTTOM
                line.contains(TOP) -> current = TOP
            }
            val match = VIEW.find(line) ?: continue
            val visibility = when (match.groupValues[1].trimStart('0').ifEmpty { "0" }) {
                "0" -> Visibility.VISIBLE
                "4" -> Visibility.HIDDEN
                "8" -> Visibility.HIDDEN
                else -> Visibility.UNKNOWN
            }
            when (current) {
                BOTTOM -> if (bottom == null) bottom = visibility
                TOP -> if (top == null) top = visibility
            }
        }
        return Panels(bottom ?: Visibility.UNKNOWN, top ?: Visibility.UNKNOWN)
    }

    /**
     * Вердикт по состоянию панелей.
     *
     * [enabled] — мы включили «полный экран», т.е. панели должны быть скрыты.
     * Успех рапортуется только при подтверждённом состоянии; «не подтверждено» —
     * не ошибка, но и не заявление «скрыты».
     */
    fun verdict(enabled: Boolean, panels: Panels): Verdict {
        val state = when (panels.hidden) {
            true -> "панели скрыты: " + panels.names(Visibility.HIDDEN).joinToString(", ")
            false -> "панели на экране: " + panels.names(Visibility.VISIBLE).joinToString(", ")
            null -> "панели: состояние не подтверждено"
        }
        return when (panels.hidden) {
            true -> Verdict(true, if (enabled) state else "$state (ожидались на экране)", !enabled)
            false -> Verdict(false, state, enabled)
            null -> Verdict(null, state, false)
        }
    }

    /* ---------------------------------------------------------------- окно */

    /** `am start` приложения в полноэкранном оконном режиме (`--windowingMode 1`). */
    fun startCommand(component: String, mode: Int = WINDOW_FULLSCREEN, display: Int = 0): String =
        "am start --display $display --windowingMode $mode -a android.intent.action.MAIN " +
            "-c android.intent.category.LAUNCHER -n ${quote(component)}"

    /** Без `--windowingMode` — на случай прошивки без поддержки флага. */
    fun plainStartCommand(component: String, display: Int = 0): String =
        "am start --display $display -a android.intent.action.MAIN " +
            "-c android.intent.category.LAUNCHER -n ${quote(component)}"

    /** Команда чтения оконных режимов задач (в строках `Task{...}` есть `mode=`). */
    fun modeProbeCommand(): String =
        "dumpsys activity activities 2>/dev/null | grep -aE 'Task\\{|RootTask'"

    /**
     * Оконный режим задачи пакета: `fullscreen`, `split-screen-primary`,
     * `freeform`, … `null` — задача не найдена.
     *
     * Сначала ищем строку, где есть и пакет, и `mode=`; иначе — блок задачи
     * (`Task{` / `RootTask`), в котором пакет встречается в следующих строках.
     */
    fun modeOf(raw: String, pkg: String): String? {
        if (pkg.isBlank()) return null
        val lines = raw.lineSequence().toList()
        for (line in lines) {
            if (!line.contains(pkg)) continue
            MODE.find(line)?.let { return it.groupValues[1].lowercase() }
        }
        for (i in lines.indices) {
            val header = lines[i]
            if (!header.contains("Task{") && !header.contains("RootTask")) continue
            val block = lines.subList(i, minOf(i + 12, lines.size)).joinToString("\n")
            if (!block.contains(pkg)) continue
            MODE.find(header)?.let { return it.groupValues[1].lowercase() }
            MODE.find(block)?.let { return it.groupValues[1].lowercase() }
        }
        return null
    }

    fun isFullscreen(mode: String?): Boolean =
        mode == "fullscreen" || mode == "1"

    /* --------------------------------------------------------- состояние */

    /**
     * Нужно ли возвращать панели при старте: тумблер выключен, но пакет EvoDeck
     * остался в `policy_control` (падение процесса, выключение ГУ, откат
     * приложения). Тогда `setFullscreen(false)` обязан сработать.
     */
    fun needsRecovery(intended: Boolean, activePkg: String?, policy: String, pkg: String): Boolean {
        if (intended) return false
        if (activePkg != null && activePkg.isNotBlank()) return true
        // Чужой wildcard `*` покрывает пакет EvoDeck, но эту настройку ставил не EvoDeck:
        // её нельзя «восстанавливать», иначе каждый старт снова шлёт агента в SystemUI.
        return pkg.isNotBlank() && MapsFullscreen.fullPackages(policy).contains(pkg)
    }

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
