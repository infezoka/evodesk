package com.evolute.evodeck.core.brakelight

/**
 * Что показать водителю (docs/BRAKE-LIGHTS.md, раздел 6). Принцип: никогда не говорить
 * «включено», если лампы не подтверждены обратной связью. В dry-run и без актуатора лампы
 * не горят — это написано прямо.
 */
enum class AutoStopKind {
    /** Мастер-выключатель OFF. На приборке ничего не показываем. */
    OFF,
    /** Мастер ON, но актуатора нет: лампы не включаются. */
    UNAVAILABLE,
    /** Dry-run: логика работает, лампы не включаются. */
    DRY_RUN,
    /** Dry-run, контроллер сейчас «включил бы» лампы. Лампы НЕ горят. */
    DRY_RUN_WOULD_LIGHT,
    /** Реальный актуатор готов (в этой сборке недостижимо). */
    READY,
    /** Реальный актуатор: команда отправлена, подтверждения ещё нет. */
    REQUESTED_UNCONFIRMED,
    /** Реальный актуатор: обратная связь подтвердила, лампы горят. */
    LIT_CONFIRMED,
    /** Сбой: лампы отпущены, рассчитывать на автостопы нельзя. */
    FAULT,
    /** Выключено после 2 сбоев за поездку. */
    TRIPPED
}

data class BrakeLightStatus(
    val kind: AutoStopKind,
    /** Строка для карточки тормоза в диагностике / главном экране. */
    val line: String,
    /** Короткая подпись под значком тормоза на приборке; null — не показывать. */
    val clusterNote: String?,
    /** Пояснение: почему такое состояние. */
    val detail: String
) {
    companion object {
        const val PREFIX = "Стопы при рекуперации"

        val DISABLED = BrakeLightStatus(AutoStopKind.OFF, "$PREFIX: выкл.", null, "мастер-выключатель OFF")

        fun of(s: BrakeLightSnapshot): BrakeLightStatus {
            val detail = s.reason
            if (s.tripped) return BrakeLightStatus(
                AutoStopKind.TRIPPED,
                "$PREFIX: выключены после ${s.faultCount} сбоев. Тормозите педалью",
                "автостоп: сбой", detail
            )
            // Выключено — всё равно говорим, что включать нечего: иначе «выкл.» читается как «можно включить».
            if (!s.master || s.state == BrakeLightState.OFF) return s.unavailable
                ?.let { DISABLED.copy(line = "$PREFIX: выкл., на этой машине недоступны", detail = it) }
                ?: DISABLED.copy(detail = detail)
            if (!s.actuatorAvailable) return BrakeLightStatus(
                AutoStopKind.UNAVAILABLE,
                "$PREFIX: недоступно — лампы не включаются",
                "автостоп: нет", s.unavailable ?: detail
            )
            if (s.state == BrakeLightState.FAULT) return BrakeLightStatus(
                AutoStopKind.FAULT,
                "$PREFIX: сбой — ${s.reason}. Тормозите педалью",
                "автостоп: сбой", detail
            )
            val lit = s.state == BrakeLightState.ACTIVE || s.state == BrakeLightState.HOLD
            if (!s.actuatorReal) return if (lit) BrakeLightStatus(
                AutoStopKind.DRY_RUN_WOULD_LIGHT,
                "$PREFIX: dry-run — сработало бы, лампы НЕ горят",
                "автостоп: тест", detail
            ) else BrakeLightStatus(
                AutoStopKind.DRY_RUN,
                "$PREFIX: dry-run — лампы не включаются",
                "автостоп: тест", detail
            )
            // Реальный актуатор (в этой сборке его нет). Горят — только по обратной связи.
            return when {
                lit && s.requested && s.feedback == true -> BrakeLightStatus(
                    AutoStopKind.LIT_CONFIRMED, "$PREFIX: горят (подтверждено)", "автостоп: горят", detail
                )
                lit && s.requested -> BrakeLightStatus(
                    AutoStopKind.REQUESTED_UNCONFIRMED, "$PREFIX: запрошены, не подтверждены",
                    "автостоп: ?", detail
                )
                else -> BrakeLightStatus(AutoStopKind.READY, "$PREFIX: готовы", "автостоп: готов", detail)
            }
        }
    }
}
