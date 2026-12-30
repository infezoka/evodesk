package com.evolute.evodeck.ui.home

/**
 * Чистые помощники разбора сохранённой раскладки главного экрана (без org.json,
 * чтобы проверяться на JVM). Сам JSON разбирает `LayoutStore.load`.
 *
 * Разбор построчный: один битый элемент или виджет неизвестного типа (например,
 * сохранённый более новой версией) пропускается, остальные остаются. Раньше
 * `WidgetKind.valueOf` бросал исключение, и вся раскладка заменялась дефолтной,
 * а следующий save затирал пользовательскую.
 */
internal object HomeLayoutParse {

    /** Название объединённой карточки сидений и обогрева руля. */
    const val COMFORT_TITLE = "Сиденья и руль"

    /** Подпись шаблона/карточки «Сиденья и руль». */
    const val COMFORT_SUBTITLE = "4 сиденья · обогрев руля"

    /**
     * Типы, которых больше нет как отдельных виджетов: имя из сохранённой
     * раскладки → текущий тип. `WHEEL_HEAT` (отдельная карточка «Обогрев руля»,
     * 1.103–1.105) влилась в [WidgetKind.SEATS].
     */
    private val LEGACY_KINDS = mapOf("WHEEL_HEAT" to WidgetKind.SEATS)

    /** Старые заголовки, которые миграция меняет на [COMFORT_TITLE] (свои — не трогаем). */
    private val LEGACY_COMFORT_TITLES = setOf("", "Сиденья", "Обогрев руля")

    /** Тип виджета по имени; неизвестное/пустое — null (без исключения). */
    fun kindOf(name: String?): WidgetKind? =
        if (name.isNullOrBlank()) null
        else WidgetKind.values().firstOrNull { it.name == name } ?: LEGACY_KINDS[name]

    /** id бывшей карточки «Обогрев руля» (и её копий `wheel_heat_<время>`). */
    fun isLegacyWheelHeat(id: String): Boolean = id == "wheel_heat" || id.startsWith("wheel_heat_")

    /**
     * Миграция «Обогрев руля» → «Сиденья и руль». К этому моменту [kindOf] уже
     * превратил тип `WHEEL_HEAT` в [WidgetKind.SEATS]; здесь:
     *  - если на экране уже есть настоящая карточка сидений — бывшая карточка руля
     *    удаляется (руль теперь в ней, дубль управления не нужен);
     *  - иначе первая бывшая карточка руля остаётся на своём месте и размере
     *    (минимум у обеих 3×2), получает id `seats` (если свободен) и новое имя;
     *    остальные копии удаляются;
     *  - заголовок по умолчанию «Сиденья» у карточек сидений меняется на
     *    [COMFORT_TITLE]; переименованные пользователем — остаются.
     * Возвращает тот же список (по ссылке), если менять нечего.
     */
    fun migrateComfort(list: List<HomeWidget>): List<HomeWidget> {
        val hasRealSeats = list.any { it.kind == WidgetKind.SEATS && !isLegacyWheelHeat(it.id) }
        val seatsIdFree = list.none { it.id == "seats" }
        var keptLegacy = false
        var changed = false
        val out = ArrayList<HomeWidget>(list.size)
        for (w in list) {
            if (w.kind != WidgetKind.SEATS) {
                out += w
                continue
            }
            if (isLegacyWheelHeat(w.id)) {
                changed = true
                if (hasRealSeats || keptLegacy) continue
                keptLegacy = true
                out += w.copy(
                    id = if (seatsIdFree) "seats" else w.id,
                    title = COMFORT_TITLE,
                    subtitle = COMFORT_SUBTITLE,
                    on = null,
                    packageName = null
                )
                continue
            }
            if (w.title.trim() in LEGACY_COMFORT_TITLES) {
                changed = true
                out += w.copy(title = COMFORT_TITLE, subtitle = COMFORT_SUBTITLE)
            } else {
                out += w
            }
        }
        return if (changed) out else list
    }

    /**
     * Разбирает [count] элементов через [item]: исключение или null у элемента —
     * элемент пропускается. Пустой результат (всё битое или массив пуст) — [fallback].
     */
    fun <T : Any> items(count: Int, fallback: List<T>, item: (Int) -> T?): List<T> =
        (0 until count.coerceAtLeast(0))
            .mapNotNull { i -> runCatching { item(i) }.getOrNull() }
            .ifEmpty { fallback }
}
