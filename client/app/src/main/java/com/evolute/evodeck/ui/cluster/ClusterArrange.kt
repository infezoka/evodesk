package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.layout.Zone
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Раскладка карточек приборки: ячейки для «Упорядочить», «Добавить» и значений по умолчанию, привязка при
 * перетаскивании. Чистая логика, пиксели 1280×480. Правила размещения не ужесточает — только предлагает.
 */
object ClusterArrange {
    const val GRID = 8
    const val CELL_W = 120
    const val CELL_H = 88
    const val LOW_H = 64
    const val GAP = 8
    /** Ближе этого направляющая притягивает. */
    const val SNAP = 6

    private fun cell(l: Int, t: Int, h: Int) = Zone(l, t, l + CELL_W, t + h)

    /**
     * Ячейки, симметричные относительно середины экрана (640): столбцы по бокам от машины, затем нижние ряды под
     * картой и медиа. Штатные зоны не задевают; порядок — порядок заполнения.
     */
    val LEFT: List<Zone> = listOf(96, 192, 288).map { cell(400, it, CELL_H) } +
        listOf(400, 272, 144, 16).map { cell(it, 408, LOW_H) }
    val RIGHT: List<Zone> = listOf(96, 192, 288).map { cell(760, it, CELL_H) } +
        listOf(760, 888, 1016, 1144).map { cell(it, 408, LOW_H) }
    val CELLS: List<Zone> = LEFT + RIGHT

    private fun cx(z: Zone) = (z.left + z.right) / 2
    private fun cy(z: Zone) = (z.top + z.bottom) / 2

    /** Место, которое виджет занимает на приборке или может занять, если размер вернуть к 100%. */
    private fun taken(w: ClusterWidget, scale: Float): List<Zone> =
        listOf(w.rect, ClusterScale.effective(w.rect, scale, w.scale))

    /**
     * Все виджеты по ячейкам: кто был слева — остаётся слева, порядок сверху вниз сохраняется, свой размер
     * становится 100% (иначе ряд не будет ровным). null — ячеек меньше, чем виджетов: ничего не меняем.
     */
    fun all(widgets: List<ClusterWidget>): List<ClusterWidget>? {
        if (widgets.size > CELLS.size) return null
        val order = compareBy<ClusterWidget>({ cy(it.rect) / (CELL_H + GAP) }, { abs(cx(it.rect) - 640) }, { it.id })
        val (l, r) = widgets.partition { cx(it.rect) < 640 }
        val left = l.sortedWith(order).toMutableList()
        val right = r.sortedWith(order).toMutableList()
        // Лишние с перегруженной стороны переходят на другую: сначала боковые столбцы, потом нижние ряды.
        fun even(from: MutableList<ClusterWidget>, to: MutableList<ClusterWidget>) {
            while (from.size > to.size + 1 && from.size > 3) to += from.removeAt(from.size - 1)
        }
        even(left, right)
        even(right, left)
        val place = left.zip(LEFT) + right.zip(RIGHT)
        val rects = place.associate { it.first.id to it.second }
        return widgets.map { it.copy(rect = rects[it.id] ?: return null, scale = ClusterScale.WIDGET_DEFAULT) }
    }

    /** Один виджет — в ближайшую свободную ячейку, остальные на месте; null — свободных нет. */
    fun one(widgets: List<ClusterWidget>, id: String, scale: Float): List<ClusterWidget>? {
        val w = widgets.firstOrNull { it.id == id } ?: return null
        val cell = freeCells(widgets.filter { it.id != id }, scale)
            .minByOrNull { sq(cx(it) - cx(w.rect)) + sq(cy(it) - cy(w.rect)) } ?: return null
        return widgets.map { if (it.id == id) it.copy(rect = cell, scale = ClusterScale.WIDGET_DEFAULT) else it }
    }

    private fun sq(v: Int) = v * v

    fun freeCells(others: List<ClusterWidget>, scale: Float): List<Zone> {
        val busy = others.flatMap { taken(it, scale) }
        return CELLS.filter { c -> busy.none { it.intersects(c) } }
    }

    /**
     * Место для нового виджета: свободная ячейка, иначе любое место без пересечений с виджетами и штатными
     * зонами, иначе — без пересечений с виджетами, иначе центр (внахлёст, человек сдвинет).
     */
    fun slotFor(widgets: List<ClusterWidget>, scale: Float): Zone {
        freeCells(widgets, scale).firstOrNull()?.let { return it }
        val spec = LayoutSpec.CLUSTER
        val busy = widgets.flatMap { taken(it, scale) }
        fun scan(avoid: List<Zone>): Zone? {
            for (t in 0..(spec.height - LOW_H) step GRID) for (l in 0..(spec.width - CELL_W) step GRID) {
                val z = cell(l, t, LOW_H)
                if (avoid.none { it.intersects(z) }) return z
            }
            return null
        }
        return scan(busy + spec.stockZones) ?: scan(busy) ?: cell(580, 208, LOW_H)
    }

    /**
     * Прямоугольник, в котором тип читается при общем размере [scale]: меньше нужного — растёт от центра, иначе
     * как есть. Для смены типа: «Энергия» не помещается в карточку «Передачи».
     */
    fun fit(kind: ClusterWidget.Kind, rect: Zone, scale: Float): Zone {
        val s = ClusterScale.normalize(scale)
        fun up(px: Int) = (ceil(px / s / GRID) * GRID).roundToInt()
        val e = ClusterScale.effective(rect, scale, ClusterScale.WIDGET_DEFAULT)
        val w = if (e.width >= ClusterCardStyle.minWidth(kind)) rect.width else up(ClusterCardStyle.minWidth(kind))
        val h = if (e.height >= ClusterCardStyle.READABLE_H) rect.height else up(ClusterCardStyle.READABLE_H)
        if (w == rect.width && h == rect.height) return rect
        val l = (cx(rect) - w / 2).coerceIn(0, LayoutSpec.CLUSTER.width - w)
        val t = (cy(rect) - h / 2).coerceIn(0, LayoutSpec.CLUSTER.height - h)
        return Zone(l, t, l + w, t + h)
    }

    /** Читается ли виджет на приборке при общем размере [scale]. */
    fun readable(w: ClusterWidget, scale: Float): Boolean =
        ClusterScale.effective(w.rect, scale, w.scale).let { ClusterCardStyle.readable(w.kind, it.width, it.height) }

    /** Направляющая: вертикаль x или горизонталь y; [gap] — равный отступ, а не выравнивание. */
    data class Guide(val vertical: Boolean, val at: Int, val gap: Boolean = false)

    data class Snap(val dx: Int, val dy: Int, val guides: List<Guide>)

    /**
     * Притянуть видимую карточку [z] к соседям [others]: края, середины, середина экрана, равные отступы. По каждой
     * оси — ближайшее совпадение в пределах [SNAP]; нет — 0, решает сетка.
     */
    fun snap(z: Zone, others: List<Zone>): Snap {
        val x = axis(z.left, z.right, others.map { Span(it.left, it.right, it.top, it.bottom) }, z.top, z.bottom, LayoutSpec.CLUSTER.width)
        val y = axis(z.top, z.bottom, others.map { Span(it.top, it.bottom, it.left, it.right) }, z.left, z.right, LayoutSpec.CLUSTER.height)
        return Snap(x?.first ?: 0, y?.first ?: 0, listOfNotNull(
            x?.let { Guide(true, it.second, it.third) }, y?.let { Guide(false, it.second, it.third) }
        ))
    }

    private class Span(val a: Int, val b: Int, val crossA: Int, val crossB: Int)

    /** Сдвиг, положение линии, равный ли это отступ. */
    private fun axis(a: Int, b: Int, spans: List<Span>, crossA: Int, crossB: Int, size: Int): Triple<Int, Int, Boolean>? {
        val out = ArrayList<Triple<Int, Int, Boolean>>()
        val mid = (a + b) / 2
        out += Triple(size / 2 - mid, size / 2, false)
        for (s in spans) {
            out += Triple(s.a - a, s.a, false)
            out += Triple(s.b - b, s.b, false)
            out += Triple((s.a + s.b) / 2 - mid, (s.a + s.b) / 2, false)
        }
        // Равные отступы — только с соседями по тому же ряду/столбцу.
        val row = spans.filter { it.crossA < crossB && crossA < it.crossB }.sortedBy { it.a }
        for (i in row.indices) for (j in i + 1 until row.size) {
            val p = row[i]
            val q = row[j]
            val gap = q.a - p.b
            if (gap <= 0) continue
            out += Triple(q.b + gap - a, q.b + gap, true)
            out += Triple(p.a - gap - b, p.a - gap, true)
            if (gap > b - a) {
                val at = p.b + (gap - (b - a)) / 2
                out += Triple(at - a, at, true)
            }
        }
        return out.filter { abs(it.first) <= SNAP }.minByOrNull { abs(it.first) * 2 + if (it.third) 1 else 0 }
    }
}
