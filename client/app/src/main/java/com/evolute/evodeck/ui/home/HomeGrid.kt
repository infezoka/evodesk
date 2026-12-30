package com.evolute.evodeck.ui.home

import kotlin.math.abs

/**
 * Чистая логика сетки главного экрана: пересечения, изменение размера,
 * папки приложений, выбор иконки пакета. Без Android — тестируется на JVM.
 */
internal object HomeGrid {
    const val COLS = 12
    const val ROWS = 6

    /** Сколько приложений держит папка. */
    const val FOLDER_MAX = 12

    /** Готовые размеры (ширина × высота в клетках) для диалога «Размер». */
    val SIZE_PRESETS: List<Pair<Int, Int>> = listOf(
        2 to 1, 2 to 2, 3 to 2, 4 to 2, 6 to 2, 3 to 3, 4 to 3, 6 to 3
    )

    /**
     * Минимальный размер карточки (клетки). Климат меньше 3×2 не помещает крупные
     * кнопки (≥ 88 dp) и уставку без обрезки; сиденью хватает 2×2 — там две
     * строки уровней, шапка и пресеты живут в 156 dp.
     */
    fun minSpan(kind: WidgetKind): Pair<Int, Int> = when (kind) {
        WidgetKind.CLIMATE -> 3 to 2
        WidgetKind.SEAT -> 2 to 2
        // Общая карточка 4 сидений: 2×2 плитки с двумя строками палочек.
        WidgetKind.SEATS -> 3 to 2
        // Педаль тормоза: крупная педаль + подпись не помещаются в 1×1 / 2×1.
        WidgetKind.BRAKE -> 2 to 2
        // Четыре колеса по две строки в 1×1 не помещаются.
        WidgetKind.TIRES -> 2 to 2
        // Остаток времени, подпись, стадия и две мощности.
        WidgetKind.CHARGE -> 2 to 2
        // Тумблеры: три плитки (Wi-Fi/BT/ADB) + две плашки (приборка, затемнение ГУ).
        // Уже 3×2 сжимает плитки меньше 48 dp — не попасть пальцем.
        WidgetKind.QUICK -> 4 to 2
        WidgetKind.VOLUME -> 3 to 2
        else -> 1 to 1
    }

    fun overlaps(a: HomeWidget, b: HomeWidget): Boolean =
        a.col < b.col + b.spanX && b.col < a.col + a.spanX &&
            a.row < b.row + b.spanY && b.row < a.row + a.spanY

    fun fits(w: HomeWidget, others: List<HomeWidget>): Boolean =
        w.col >= 0 && w.row >= 0 && w.col + w.spanX <= COLS && w.row + w.spanY <= ROWS &&
            others.none { it.id != w.id && overlaps(w, it) }

    /**
     * Сдвиг карточки на (dCol,dRow): свободное место — просто перенос; занятое одной
     * карточкой — обмен позициями; папка под курсором — перенос внутрь. При обмене
     * обязательно проверяется, что переставленная карточка не перекрывает соседа
     * (сдвиг на 1–2 клетки в плотной сетке иначе накладывал карточки друг на друга).
     * null — ход невозможен.
     */
    fun move(list: List<HomeWidget>, w: HomeWidget, dCol: Int, dRow: Int): List<HomeWidget>? {
        val current = list.firstOrNull { it.id == w.id } ?: return null
        val moved = current.copy(
            col = (current.col + dCol).coerceIn(0, COLS - current.spanX),
            row = (current.row + dRow).coerceIn(0, ROWS - current.spanY)
        )
        val others = list.filter { it.id != current.id }
        if (fits(moved, others)) {
            return list.map { if (it.id == current.id) moved else it }
        }
        val hit = others.filter { overlaps(moved, it) }
        val intoFolder = hit.singleOrNull()
            ?.takeIf { it.kind == WidgetKind.FOLDER }
            ?.let { dropIntoFolder(list, current, it) }
        if (intoFolder != null) return intoFolder
        if (hit.size != 1) return null
        val o = hit.first()
        val swapped = o.copy(col = current.col, row = current.row)
        val inBounds = swapped.col in 0..(COLS - swapped.spanX) &&
            swapped.row in 0..(ROWS - swapped.spanY)
        val rest = list.filter { it.id != current.id && it.id != o.id }
        if (!inBounds || !fits(moved, rest) || !fits(swapped, rest) || overlaps(moved, swapped)) {
            return null
        }
        return list.map {
            when (it.id) {
                current.id -> moved
                o.id -> swapped
                else -> it
            }
        }
    }

    /**
     * Новый размер карточки. Сначала пробуем на месте (с прижатием к краю сетки),
     * иначе — ближайшая свободная позиция. null — места нет нигде.
     */
    fun resize(list: List<HomeWidget>, w: HomeWidget, spanX: Int, spanY: Int): HomeWidget? {
        val (minX, minY) = minSpan(w.kind)
        if (spanX < minX || spanY < minY) return null
        val sx = spanX.coerceIn(1, COLS)
        val sy = spanY.coerceIn(1, ROWS)
        val others = list.filter { it.id != w.id }
        val inPlace = w.copy(
            spanX = sx, spanY = sy,
            col = w.col.coerceAtMost(COLS - sx),
            row = w.row.coerceAtMost(ROWS - sy)
        )
        if (fits(inPlace, others)) return inPlace
        val candidates = buildList {
            for (r in 0..(ROWS - sy)) for (c in 0..(COLS - sx)) add(c to r)
        }.sortedWith(compareBy({ abs(it.first - w.col) + abs(it.second - w.row) }, { it.second }, { it.first }))
        for ((c, r) in candidates) {
            val probe = inPlace.copy(col = c, row = r)
            if (fits(probe, others)) return probe
        }
        return null
    }

    /**
     * Поставить новый виджет или дубликат: при тесной сетке пробуем 2×2 и 1×1,
     * но никогда не меньше [minSpan] (как resize).
     */
    fun place(list: List<HomeWidget>, w: HomeWidget): HomeWidget? {
        // Новый id — до проверки места: fits пропускает карточку с тем же id, и вторая
        // такая же вставала поверх первой.
        val id = if (list.any { it.id == w.id }) "${w.id}_${System.currentTimeMillis()}" else w.id
        val (minX, minY) = minSpan(w.kind)
        val variants = listOf(w.spanX to w.spanY, 2 to 2, 1 to 1)
            .map { (sx, sy) -> maxOf(sx, minX) to maxOf(sy, minY) }
            .distinct()
        for ((sx, sy) in variants) {
            if (sx > COLS || sy > ROWS) continue
            for (r in 0..(ROWS - sy)) {
                for (c in 0..(COLS - sx)) {
                    val probe = w.copy(id = id, col = c, row = r, spanX = sx, spanY = sy)
                    if (fits(probe, list)) return probe
                }
            }
        }
        return null
    }

    /** Применить [resize] к списку; null — не поместилось. */
    fun applyResize(list: List<HomeWidget>, w: HomeWidget, spanX: Int, spanY: Int): List<HomeWidget>? {
        val r = resize(list, w, spanX, spanY) ?: return null
        return list.map { if (it.id == w.id) r else it }
    }

    // ------------------------------------------------------------ иконки и папки

    /** Карточка — чужое приложение, добавленное пользователем: её можно класть в папку. */
    fun isUserApp(w: HomeWidget): Boolean =
        w.kind == WidgetKind.APP && !w.ours && !w.packageName.isNullOrBlank()

    /**
     * Пакет, чью иконку показываем на карточке. Только для приложений, добавленных
     * из списка (`pkg:…`): у штатных карточек линейные иконки.
     */
    fun iconPackage(w: HomeWidget): String? =
        w.packageName?.takeIf { isUserApp(w) && w.id.startsWith("pkg:") }

    /** Превратить карточку приложения в папку с этим приложением (на том же месте). */
    fun toFolder(app: HomeWidget, id: String): HomeWidget? {
        if (!isUserApp(app)) return null
        return app.copy(
            id = id,
            kind = WidgetKind.FOLDER,
            title = "Папка",
            subtitle = "",
            glyph = "▦",
            packageName = null,
            packages = listOf(app.packageName!!)
        )
    }

    /**
     * Перетаскивание приложения на папку: приложение исчезает с сетки, его пакет
     * добавляется в конец папки. null — нельзя (не приложение, не папка, переполнение).
     */
    fun dropIntoFolder(list: List<HomeWidget>, app: HomeWidget, folder: HomeWidget): List<HomeWidget>? {
        if (!isUserApp(app) || folder.kind != WidgetKind.FOLDER || app.id == folder.id) return null
        val pkg = app.packageName!!
        val packages = if (pkg in folder.packages) folder.packages else folder.packages + pkg
        if (packages.size > FOLDER_MAX) return null
        return list.mapNotNull {
            when (it.id) {
                app.id -> null
                folder.id -> it.copy(packages = packages)
                else -> it
            }
        }
    }

    /** Новый состав папки из диалога выбора; порядок — как был, новые в конец. */
    fun setFolderApps(folder: HomeWidget, picked: List<String>): HomeWidget {
        val keep = folder.packages.filter { it in picked }
        val added = picked.filter { it !in keep }
        return folder.copy(packages = (keep + added).distinct().take(FOLDER_MAX))
    }

    /** Подпись папки на карточке. */
    fun folderSubtitle(folder: HomeWidget): String = when (val n = folder.packages.size) {
        0 -> "пусто — нажмите, чтобы выбрать"
        else -> "$n ${plural(n, "приложение", "приложения", "приложений")}"
    }

    /** Сетка иконок папки: сколько колонок/строк и какого размера иконки. */
    data class FolderGrid(
        val cols: Int,
        val rows: Int,
        /** Сторона иконки, dp. */
        val iconDp: Float,
        /** Сколько приложений реально показать (остальные — в списке по тапу). */
        val shown: Int
    )

    /**
     * Раскладка иконок папки под её фактическую область (dp, уже без отступов).
     *
     * Иконки растут вместе с карточкой: берём максимальную сетку, в которой иконка
     * не мельче [minIconDp], и предпочитаем вариант, показывающий все приложения.
     * Если всё не влезает — показываем меньше приложений, но крупнее (без «мелкой
     * сетки» и без пустого места внизу: конфигурация всегда заполняет область).
     */
    fun folderGrid(
        widthDp: Float,
        heightDp: Float,
        count: Int,
        gapDp: Float,
        maxIconDp: Float = 140f
    ): FolderGrid {
        if (count <= 0) return FolderGrid(0, 0, 0f, 0)
        val w = widthDp.coerceAtLeast(1f)
        val h = heightDp.coerceAtLeast(1f)
        val gap = gapDp.coerceAtLeast(0f)
        val maxSide = minOf(w, h)
        // «Мелко» начинается ниже 42–46% меньшей стороны, но не ниже 22 dp.
        val limit = (maxSide * 0.42f).coerceIn(22f, 46f)
        var all: FolderGrid? = null
        var part: FolderGrid? = null
        for (cols in 1..4) {
            for (rows in 1..3) {
                val cellW = (w - gap * (cols - 1)) / cols
                val cellH = (h - gap * (rows - 1)) / rows
                val icon = minOf(cellW, cellH).coerceAtMost(maxIconDp)
                if (icon < limit) continue
                val cells = cols * rows
                val g = FolderGrid(cols, rows, icon, minOf(cells, count))
                if (cells >= count) {
                    // Крупнее иконка; при равном размере — меньше «лишних» ячеек,
                    // чтобы раскладка не оставляла пустых мест в ряду.
                    val unused = cells - count
                    val bestUnused = all?.let { it.cols * it.rows - count } ?: Int.MAX_VALUE
                    if (all == null || icon > all.iconDp + 0.5f ||
                        (kotlin.math.abs(icon - all.iconDp) <= 0.5f && unused < bestUnused)
                    ) all = g
                }
                if (part == null || g.shown > part.shown ||
                    (g.shown == part.shown && g.iconDp > part.iconDp)
                ) part = g
            }
        }
        // Всё влезает — показываем всё максимально крупно; иначе — меньше, но крупнее.
        return all ?: part ?: FolderGrid(1, 1, maxSide.coerceAtMost(maxIconDp), 1)
    }

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val m100 = n % 100
        val m10 = n % 10
        return when {
            m100 in 11..14 -> many
            m10 == 1 -> one
            m10 in 2..4 -> few
            else -> many
        }
    }
}
