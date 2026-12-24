package com.evolute.evodeck.ui.cluster

/**
 * Тема (палитра) Android-слоя приборки EvoDeck.
 *
 * Меняет только окна EvoDeck на дисплее 1: фон ([ClusterBackdropView]), общую панель под
 * сеткой, стекло карточек и акценты типов данных. QNX-сцены, `.kzb`, rootfs и PPS не
 * затрагиваются — штатные спидометр, лампы и передача остаются как есть.
 *
 * Чистая модель (без Android): цвета — ARGB `Int`, поиск и fallback покрыты тестами.
 * [COSMOS] повторяет исходную палитру фона, панели, карточек и виджета дверей 1:1. Исключение —
 * виджет тормоза: с 1.95 его стекло и контур берутся из карточки темы ([BrakePalette.of]).
 *
 * Цвета орбит, звёзд и контура хранятся непрозрачными; прозрачность задаёт место
 * отрисовки ([withAlpha]), как и раньше в коде слоя.
 */
data class ClusterSkin(
    val id: String,
    val title: String,
    /** Полноэкранный фон: градиент сверху вниз. */
    val bgTop: Int,
    val bgBottom: Int,
    /** Две мягкие авроры фона (с альфой). */
    val auroraA: Int,
    val auroraB: Int,
    /** Звёзды: яркие и тусклые. */
    val star: Int,
    val starDim: Int,
    /** Орбиты фона и общей панели. */
    val orbit: Int,
    val orbit2: Int,
    /** Общая панель под сеткой карточек (с альфой). */
    val panelTop: Int,
    val panelBottom: Int,
    /** Стекло карточки (с альфой) и контур. */
    val cardTop: Int,
    val cardBottom: Int,
    val outline: Int,
    /** Акценты типов данных (точка, штрих, орбита карточки). */
    val accent: Int,
    val accent2: Int,
    val ok: Int,
    val warn: Int,
    /** Цвет активного тормоза/опасности (остаётся тёплым во всех скинах). */
    val danger: Int,
    val cool: Int,
    val muted: Int
) {
    /** Все цвета темы — для проверки валидности. */
    fun colors(): List<Int> = listOf(
        bgTop, bgBottom, auroraA, auroraB, star, starDim, orbit, orbit2,
        panelTop, panelBottom, cardTop, cardBottom, outline,
        accent, accent2, ok, warn, danger, cool, muted
    )

    /**
     * Акцент типа данных в этой теме: базовый цвет [ClusterOrbit.kindColor] переводится
     * в соответствующую роль темы (accent/accent2/ok/warn/cool/muted).
     */
    fun kindColor(kind: ClusterWidget.Kind): Int = remap(ClusterOrbit.kindColor(kind))

    /** Перевод цвета исходной палитры в цвет темы; незнакомый цвет — как есть. */
    fun remap(base: Int): Int = when (base) {
        BASE_ACCENT -> accent
        BASE_ACCENT2 -> accent2
        BASE_OK -> ok
        BASE_WARN -> warn
        BASE_COOL -> cool
        BASE_MUTED -> muted
        else -> base
    }

    companion object {
        // Исходная палитра слоя (EvoTheme), из неё строится COSMOS.
        const val BASE_ACCENT = 0xFF8EA6FF.toInt()
        const val BASE_ACCENT2 = 0xFFB79CFF.toInt()
        const val BASE_OK = 0xFF62E6B0.toInt()
        const val BASE_WARN = 0xFFFFC57A.toInt()
        const val BASE_COOL = 0xFF7FD7FF.toInt()
        const val BASE_MUTED = 0xFF8E9ABF.toInt()

        const val DEFAULT_ID = "cosmos"

        /** Текущая палитра EvoDeck 1:1 (фон — ClusterBackdropSpec, карточки — ClusterCardPainter). */
        val COSMOS = ClusterSkin(
            id = DEFAULT_ID,
            title = "Космос",
            bgTop = 0xFF05070E.toInt(),
            bgBottom = 0xFF0E1430.toInt(),
            auroraA = 0x337A4FC8,
            auroraB = 0x2260C8FF,
            star = 0xFFDCE6FF.toInt(),
            starDim = 0xFFB9C8FF.toInt(),
            orbit = BASE_ACCENT,
            orbit2 = BASE_ACCENT2,
            panelTop = 0x6E0A0F22,
            panelBottom = 0x8C05070E.toInt(),
            cardTop = 0xF2151C3A.toInt(),
            cardBottom = 0xE6070A16.toInt(),
            outline = BASE_ACCENT,
            accent = BASE_ACCENT,
            accent2 = BASE_ACCENT2,
            ok = BASE_OK,
            warn = BASE_WARN,
            danger = 0xFFFF7E9B.toInt(),
            cool = BASE_COOL,
            muted = BASE_MUTED
        )

        /** Северное сияние: бирюза и зелень на тёмно-изумрудном. */
        val AURORA = ClusterSkin(
            id = "aurora",
            title = "Северное сияние",
            bgTop = 0xFF03100F.toInt(),
            bgBottom = 0xFF06221F.toInt(),
            auroraA = 0x3346E0A0,
            auroraB = 0x2240B8FF,
            star = 0xFFD8FFF2.toInt(),
            starDim = 0xFFA8DCCB.toInt(),
            orbit = 0xFF5FE3C0.toInt(),
            orbit2 = 0xFF7FD7FF.toInt(),
            panelTop = 0x6E06161A,
            panelBottom = 0x8C030A0C.toInt(),
            cardTop = 0xF20E2328.toInt(),
            cardBottom = 0xE6050C10.toInt(),
            outline = 0xFF5FE3C0.toInt(),
            accent = 0xFF5FE3C0.toInt(),
            accent2 = 0xFF7FD7FF.toInt(),
            ok = 0xFF8CF08A.toInt(),
            warn = 0xFFFFC57A.toInt(),
            danger = 0xFFFF6F8F.toInt(),
            cool = 0xFF9BE8FF.toInt(),
            muted = 0xFF8EB5AE.toInt()
        )

        /** Закат: тёплые коралл и янтарь на тёмно-бордовом. */
        val SUNSET = ClusterSkin(
            id = "sunset",
            title = "Закат",
            bgTop = 0xFF12060A.toInt(),
            bgBottom = 0xFF2A0E1A.toInt(),
            auroraA = 0x33FF7A59,
            auroraB = 0x22FFB347,
            star = 0xFFFFE6D6.toInt(),
            starDim = 0xFFE0B8A8.toInt(),
            orbit = 0xFFFF9A6B.toInt(),
            orbit2 = 0xFFFF6F91.toInt(),
            panelTop = 0x6E1C0A12,
            panelBottom = 0x8C0C0408.toInt(),
            cardTop = 0xF2281420.toInt(),
            cardBottom = 0xE60F060B.toInt(),
            outline = 0xFFFF9A6B.toInt(),
            accent = 0xFFFF9A6B.toInt(),
            accent2 = 0xFFFF6F91.toInt(),
            ok = 0xFF7FE0A0.toInt(),
            warn = 0xFFFFD166.toInt(),
            danger = 0xFFFF6B6B.toInt(),
            cool = 0xFFFFB38A.toInt(),
            muted = 0xFFBFA29A.toInt()
        )

        /** Графит: нейтральная, почти монохромная; ok/warn сохраняют смысл цвета. */
        val MONO = ClusterSkin(
            id = "mono",
            title = "Графит",
            bgTop = 0xFF050505.toInt(),
            bgBottom = 0xFF121418.toInt(),
            auroraA = 0x22A0A8B8,
            auroraB = 0x1890A0B0,
            star = 0xFFE6E8EC.toInt(),
            starDim = 0xFFA8ACB4.toInt(),
            orbit = 0xFFB8C0CC.toInt(),
            orbit2 = 0xFF8A93A0.toInt(),
            panelTop = 0x6E0E1014,
            panelBottom = 0x8C050607.toInt(),
            cardTop = 0xF2181A1F.toInt(),
            cardBottom = 0xE607080A.toInt(),
            outline = 0xFFB8C0CC.toInt(),
            accent = 0xFFD6DCE6.toInt(),
            accent2 = 0xFFAEB6C2.toInt(),
            ok = BASE_OK,
            warn = BASE_WARN,
            danger = 0xFFFF8A8A.toInt(),
            cool = 0xFFC0CCD8.toInt(),
            muted = 0xFF8E939C.toInt()
        )

        /** Порядок в списке выбора. Первая — тема по умолчанию. */
        val ALL: List<ClusterSkin> = listOf(COSMOS, AURORA, SUNSET, MONO)

        val DEFAULT: ClusterSkin = COSMOS

        /** id из настроек → нормализованный id известной темы; неизвестный/пустой → [DEFAULT_ID]. */
        fun normalizeId(raw: String?): String {
            val id = raw?.trim()?.lowercase().orEmpty()
            return ALL.firstOrNull { it.id == id }?.id ?: DEFAULT_ID
        }

        /** Тема по id; неизвестный id — [DEFAULT] (космос), никогда не падает. */
        fun byId(raw: String?): ClusterSkin {
            val id = normalizeId(raw)
            return ALL.firstOrNull { it.id == id } ?: DEFAULT
        }

        /** Цвет с заменённой альфой (0..255). */
        fun withAlpha(color: Int, a: Int): Int = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
    }
}
