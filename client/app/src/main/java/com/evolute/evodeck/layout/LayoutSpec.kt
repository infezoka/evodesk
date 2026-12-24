package com.evolute.evodeck.layout

/** Прямоугольник в пикселях экрана. */
data class Zone(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun intersects(o: Zone): Boolean =
        left < o.right && o.left < right && top < o.bottom && o.top < bottom

    fun contains(o: Zone): Boolean =
        o.left >= left && o.top >= top && o.right <= right && o.bottom <= bottom

    fun inflated(px: Int): Zone = Zone(left - px, top - px, right + px, bottom + px)

    companion object {
        fun parse(s: String): Zone {
            val p = s.split(',').map { it.trim().toInt() }
            require(p.size == 4) { "zone: $s" }
            return Zone(p[0], p[1], p[2], p[3])
        }
    }
}

data class WidgetPlacement(
    val id: String,
    val type: String,
    val rect: Zone
)

/**
 * Профиль раскладки: зоны штатной приборки, лимиты и список виджетов.
 * Один и тот же валидатор используется редактором и сервисом :cluster.
 *
 * [enforceZones] — строгий режим (до 1.82): виджет только целиком внутри [allowed] и
 * не ближе [marginPx] к [forbidden]. Выключен — зоны лишь справочная схема штатной
 * приборки, виджет можно ставить куда угодно в пределах экрана, в т.ч. поверх карты.
 * [allowOverlap] — разрешено ли виджетам перекрывать друг друга.
 */
data class LayoutSpec(
    val profile: String,
    val width: Int,
    val height: Int,
    val zonesVersion: String,
    val allowed: List<Zone>,
    val forbidden: List<Zone>,
    val maxWidgets: Int,
    val minWidth: Int,
    val minHeight: Int,
    val marginPx: Int,
    val widgets: List<WidgetPlacement>,
    val enforceZones: Boolean = true,
    val allowOverlap: Boolean = false
) {
    /** Зоны штатной приборки (резерв, карта, медиа, звонок) — для схемы в редакторе. */
    val stockZones: List<Zone> get() = forbidden

    companion object {
        /**
         * Две резервные зоны дисплея 1: индикатор 55×55 в (121,17) и шкала 200×44 в (537,434).
         * Геометрия закреплена в сохранённых раскладках, поэтому зоны держим запретными —
         * раскладка остаётся валидной без переноса виджетов.
         */
        val RESERVED_INDICATOR = Zone(121, 17, 176, 72)
        val RESERVED_SCALE = Zone(537, 434, 737, 478)
        val RESERVED_OVERLAYS: List<Zone> = listOf(RESERVED_INDICATOR, RESERVED_SCALE)

        /** Карта навигации на приборке (окно Android-навигатора, позицию задаёт система). */
        val STOCK_MAP = Zone(88, 96, 358, 382)
        /** Медиа (com.seres.media.listen). */
        val STOCK_MEDIA = Zone(936, 124, 1176, 356)
        /** Всплывающее окно звонка. */
        val STOCK_CALL = Zone(896, 72, 1216, 408)

        /** Зоны штатной приборки (QNX/системные окна). */
        val STOCK_FORBIDDEN: List<Zone> = listOf(STOCK_MAP, STOCK_MEDIA, STOCK_CALL)

        /**
         * Зоны сняты в B1; менять только вместе с zonesVersion и повторной проверкой.
         * С 1.82 размещение свободное (по просьбе пользователя): зоны не запрещают, а
         * только рисуются схемой; ограничения — экран 1280×480, минимум 80×48, 11 виджетов.
         * Строгие правила B1 доступны через `CLUSTER.copy(enforceZones = true, allowOverlap = false)`.
         */
        val CLUSTER = LayoutSpec(
            profile = "cluster",
            width = 1280,
            height = 480,
            zonesVersion = "b1-v1",
            allowed = listOf(
                Zone(400, 0, 850, 80),
                Zone(400, 120, 850, 410),
                Zone(0, 390, 520, 480),
                Zone(740, 410, 1280, 480),
                // Полосы слева/справа от штатной машины: чтобы разносить мелкие
                // виджеты вокруг неё, не закрывая карту/медиа/звонок (фото 21.12.2026).
                Zone(374, 96, 520, 382),
                Zone(760, 96, 880, 382)
            ),
            // Слева направо: индикатор, шкала, карта, медиа, звонок.
            forbidden = RESERVED_OVERLAYS + STOCK_FORBIDDEN,
            // 11: время, передача, скорость, топливо, мощность, заряд, t ВВБ, запас, климат, тормоз, двери.
            maxWidgets = 11,
            minWidth = 80,
            minHeight = 48,
            marginPx = 16,
            widgets = emptyList(),
            enforceZones = false,
            allowOverlap = true
        )

        /** Прежние строгие правила B1 (белый список, отступ 16 px, без пересечений). */
        val CLUSTER_STRICT = CLUSTER.copy(enforceZones = true, allowOverlap = false)
    }
}

enum class Violation {
    OUT_OF_BOUNDS,
    NOT_IN_ALLOWED_ZONE,
    FORBIDDEN_ZONE,
    OVERLAP,
    TOO_SMALL,
    TOO_MANY
}

data class ValidationResult(
    val ok: Boolean,
    val violations: List<Violation>
)

object ZoneValidator {

    fun validate(spec: LayoutSpec, widgets: List<WidgetPlacement>): ValidationResult {
        val out = mutableListOf<Violation>()
        if (widgets.size > spec.maxWidgets) out += Violation.TOO_MANY

        val screen = Zone(0, 0, spec.width, spec.height)
        widgets.forEachIndexed { i, w ->
            if (!screen.contains(w.rect)) out += Violation.OUT_OF_BOUNDS
            if (w.rect.width < spec.minWidth || w.rect.height < spec.minHeight) out += Violation.TOO_SMALL
            if (spec.enforceZones) {
                if (spec.allowed.none { it.contains(w.rect) }) out += Violation.NOT_IN_ALLOWED_ZONE
                if (spec.forbidden.any { it.inflated(spec.marginPx).intersects(w.rect) }) {
                    out += Violation.FORBIDDEN_ZONE
                }
            }
            if (!spec.allowOverlap) {
                for (j in (i + 1) until widgets.size) {
                    if (w.rect.intersects(widgets[j].rect)) out += Violation.OVERLAP
                }
            }
        }
        return ValidationResult(out.isEmpty(), out.distinct())
    }
}
