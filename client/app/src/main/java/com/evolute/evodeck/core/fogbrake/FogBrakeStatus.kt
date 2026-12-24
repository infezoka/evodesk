package com.evolute.evodeck.core.fogbrake

enum class FogStatusKind {
    DISABLED,
    ARMING,
    ACTIVE_STEADY,
    ACTIVE_BLINK,
    USER_OWNED,
    FAULT,
    TRIPPED
}

data class FogBrakeStatus(
    val kind: FogStatusKind,
    val line: String,
    val detail: String,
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

        fun of(s: FogBrakeSnapshot): FogBrakeStatus {
            val detail = s.reason
            if (s.tripped) return FogBrakeStatus(
                FogStatusKind.TRIPPED,
                "$PREFIX: защита",
                "Нажмите «Сбросить ошибку»",
                "ПТФ-стоп: ошибка"
            )
            return when (s.state) {
                FogState.OFF -> DISABLED.copy(detail = detail)
                FogState.FAULT -> FogBrakeStatus(
                    FogStatusKind.FAULT,
                    "$PREFIX: нет связи",
                    "Проверьте подключение",
                    "ПТФ-стоп: ошибка"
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
