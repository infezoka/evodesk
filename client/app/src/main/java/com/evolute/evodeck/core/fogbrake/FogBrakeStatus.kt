package com.evolute.evodeck.core.fogbrake

import com.evolute.evodeck.core.compat.WriteGate

enum class FogStatusKind {
    DISABLED,
    /** Включено, но команда лампе на этой машине закрыта ([FogBlock]): моста нет, лампой не управляем. */
    BLOCKED,
    ARMING,
    ACTIVE_STEADY,
    ACTIVE_BLINK,
    USER_OWNED,
    FAULT,
    TRIPPED;

    /** Автоматика действительно может зажечь лампу. */
    val working: Boolean get() = this != DISABLED && this != BLOCKED && this != FAULT && this != TRIPPED
}

/**
 * Почему задними ПТФ управлять нельзя. Только объясняет: команду по-прежнему останавливают `WriteGate` и право выученной команды в
 * [CarServeLink.set].
 */
data class FogBlock(val short: String, val detail: String) {
    companion object {
        /** [learned] — действует команда, проверенная на этой машине; [refusal] — ответ `WriteGate`; [learnWhy] — почему выученная не взята. */
        fun of(learned: Boolean, refusal: String?, learnWhy: String? = null): FogBlock? = when {
            learned || refusal == null -> null
            refusal == WriteGate.UNKNOWN -> FogBlock("прошивка ещё не проверена", "Команда лампе откроется после проверки прошивки, обычно через несколько секунд")
            else -> FogBlock(
                "закрыто, другая прошивка",
                (learnWhy?.let { "Проверенная команда не действует: $it. " } ?: "У команды задних ПТФ здесь другой номер. ") +
                    "Лампой не управляем. Открыть: «Обучение действиям» → задние ПТФ → «Проверить команду»"
            )
        }
    }
}

data class FogBrakeStatus(
    val kind: FogStatusKind,
    val line: String,
    val detail: String,
    /** Отдельная подпись на приборке; состояние педали она не заменяет ([com.evolute.evodeck.ui.cluster.BrakeCaption]). */
    val clusterNote: String?
) {
    companion object {
        const val PREFIX = "ПТФ-стоп"

        val DISABLED = FogBrakeStatus(
            FogStatusKind.DISABLED,
            "$PREFIX: выкл.",
            "Автоматика задних ПТФ выключена",
            null
        )

        /** Выключено; [block] — включать здесь пока нечего, и это видно до включения. */
        fun disabled(block: FogBlock?): FogBrakeStatus =
            if (block == null) DISABLED else DISABLED.copy(line = "$PREFIX: выкл. · ${block.short}", detail = block.detail)

        fun of(s: FogBrakeSnapshot, block: FogBlock? = null): FogBrakeStatus {
            val detail = s.reason
            if (block != null && s.master) return FogBrakeStatus(
                FogStatusKind.BLOCKED, "$PREFIX: ${block.short}", block.detail, "$PREFIX: закрыто"
            )
            if (s.tripped) return FogBrakeStatus(
                FogStatusKind.TRIPPED,
                "$PREFIX: защита",
                "Нажмите «Сбросить ошибку»",
                "$PREFIX: защита"
            )
            return when (s.state) {
                FogState.OFF -> DISABLED.copy(detail = detail)
                FogState.FAULT -> FogBrakeStatus(
                    FogStatusKind.FAULT,
                    if (s.linked) "$PREFIX: сбой" else "$PREFIX: нет связи",
                    detail,
                    // Моста нет — это не сбой автоматики: так бывает секунды после каждого включения ГУ.
                    if (s.linked) "$PREFIX: сбой" else "$PREFIX: нет связи"
                )
                FogState.USER_OWNED -> FogBrakeStatus(
                    FogStatusKind.USER_OWNED,
                    "$PREFIX: ПТФ включены вручную",
                    "Автоматика не вмешивается",
                    null
                )
                FogState.ARMING -> FogBrakeStatus(
                    FogStatusKind.ARMING,
                    "$PREFIX: готов",
                    detail,
                    if (s.reason.contains("ближний свет") || s.reason.contains("AUTO"))
                        "ПТФ-стоп: нужен свет/AUTO" else null
                )
                FogState.ACTIVE -> {
                    val blink = s.blink
                    FogBrakeStatus(
                        if (blink) FogStatusKind.ACTIVE_BLINK else FogStatusKind.ACTIVE_STEADY,
                        if (blink) "$PREFIX: моргает" else "$PREFIX: горят",
                        detail,
                        if (blink) "ПТФ-стоп: моргает" else "ПТФ-стоп: горят"
                    )
                }
            }
        }
    }
}
