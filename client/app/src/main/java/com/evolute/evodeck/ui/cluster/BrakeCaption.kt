package com.evolute.evodeck.ui.cluster

/**
 * Подпись карточки BRAKE на приборке: крупная строка — событие, мелкая — состояние стопов.
 * Чистый Kotlin без Android, покрыт BrakeCaptionTest.
 *
 * Обратной связи по стоп-лампам в машине нет, поэтому показываем только то, что известно:
 * - педаль нажата — «педаль» / «горят»: стопы зажигает штатная проводка, стопы EvoDeck не нужны;
 * - педаль отпущена, сильная рекуперация — «рекуп.» / «не горят»: машина замедляется,
 *   а сзади этого не видят;
 * - педаль отпущена, рекуперации нет — «педаль» / «свободна»;
 * - данных о педали нет — «—», даже при рекуперации: горят ли стопы, неизвестно.
 *
 * Состояние автостопов и ПТФ-стопа — отдельная подпись ([Lines.feature]); педаль и стопы она не заменяет.
 *
 * Фразы короткие не случайно: в узкой карточке на строку остаётся около 80 px, и «стопы не горят»
 * стали бы нечитаемо мелкими.
 */
object BrakeCaption {

    /** Порог сильной рекуперации по мощности, кВт (минус — батарея заряжается). */
    const val STRONG_REGEN_KW = -5.0

    const val LABEL_PEDAL = "педаль"
    const val LABEL_REGEN = "рекуп."
    const val NO_DATA = "—"

    /** Педаль нажата: стопы зажигает штатная проводка педали. */
    const val LIT = "горят"

    /** Педаль отпущена, сильная рекуперация: замедление есть, стопов нет. */
    const val NOT_LIT = "не горят"

    /** Не «отпущена»: мельком читается как «опущена», то есть нажата. */
    const val RELEASED = "свободна"

    /**
     * Строки карточки: [label] крупно, [note] под ней мельче (null — одна строка), [feature] — отдельно, автостопы или ПТФ
     * (null — выключены или сказать нечего).
     */
    data class Lines(val label: String, val note: String?, val feature: String? = null)

    /** Что показать в карточке: состояние значка (фары, цвет) и строки. */
    data class Card(val state: BrakeLampState, val lines: Lines)

    /**
     * Сильная рекуперация: признак потока (`regen` в vehicle.json) или мощность
     * не выше [STRONG_REGEN_KW]. NaN и null — «нет данных», не рекуперация.
     */
    fun strongRegen(powerKw: Double?, regen: Boolean): Boolean =
        regen || (powerKw != null && powerKw <= STRONG_REGEN_KW)

    /** Крупная строка: событие. Для обеих «педальных» состояний это педаль, их различает подпись. */
    fun label(s: BrakeLampState): String = when (s) {
        BrakeLampState.BRAKE, BrakeLampState.IDLE -> LABEL_PEDAL
        BrakeLampState.REGEN -> LABEL_REGEN
        BrakeLampState.UNKNOWN -> NO_DATA
    }

    /** Состояние стопов или педали второй строкой; null — сказать нечего. */
    fun statusNote(s: BrakeLampState): String? = when (s) {
        BrakeLampState.BRAKE -> LIT
        BrakeLampState.REGEN -> NOT_LIT
        BrakeLampState.IDLE -> RELEASED
        BrakeLampState.UNKNOWN -> null
    }

    /** Строки для известного состояния значка. [featureNote] — [BrakeFrame.feature]; данных нет — не показываем и её. */
    fun lines(state: BrakeLampState, featureNote: String?): Lines =
        Lines(label(state), statusNote(state), featureNote?.takeIf { it.isNotBlank() })

    private const val FOG_LONG = "ПТФ-стоп: "

    /** Подпись [feature] от полной к короткой: «ПТФ-стоп: нет связи» → «ПТФ: нет связи». */
    fun featureLabels(feature: String?): List<String> = when {
        feature == null -> emptyList()
        feature.startsWith(FOG_LONG) -> listOf(feature, "ПТФ: " + feature.removePrefix(FOG_LONG))
        else -> listOf(feature)
    }

    /**
     * Карточка по данным потока: [brake] — педаль (null — сигнала нет), [powerKw] — мощность,
     * [regen] — признак рекуперации из vehicle.json, [fresh] — данные не устарели,
     * [standing] — машина стоит ([com.evolute.evodeck.core.VehicleGateway.standing]): рекуперации быть не может.
     */
    fun of(
        fresh: Boolean, brake: Boolean?, powerKw: Double?, regen: Boolean, featureNote: String?,
        standing: Boolean = false
    ): Card {
        val state = BrakeLamp.state(fresh, brake, !standing && strongRegen(powerKw, regen))
        return Card(state, lines(state, featureNote.takeIf { fresh }))
    }
}
