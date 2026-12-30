package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.VehicleGateway

/**
 * Карточка «Тормоз» из `vehicle.json` (процесс `:cluster`). Чистая логика: [card] получает чтение ключа, а не сам JSON.
 * Педаль и ПТФ/автостопы — независимые ключи, поэтому сбой одного не прячет другое.
 */
object BrakeFrame {

    /** [get] — значение ключа или null. Нет `brake` — педаль неизвестна, прочерк. */
    fun card(fresh: Boolean, get: (String) -> Any?): BrakeCaption.Card {
        if (!fresh) return BrakeCaption.of(false, null, null, false, null)
        fun num(key: String): Double? = (get(key) as? Number)?.toDouble()?.takeIf { !it.isNaN() }
        fun flag(key: String): Boolean? = when (val v = get(key)) {
            is Boolean -> v
            is Number -> v.toDouble() != 0.0
            else -> null
        }
        val batt = num("batt")
        return BrakeCaption.of(
            fresh = true, brake = flag("brake"), powerKw = batt,
            // Старый формат без `regen` — по мощности и оборотам.
            regen = flag("regen") ?: VehicleGateway.isRegen(batt, num("current"), num("engineRpm")),
            featureNote = feature(flag("fogLamp"), get("fogBrakeNote") as? String, get("autoStopNote") as? String),
            standing = VehicleGateway.standing(num("speed")?.toInt())
        )
    }

    /** Одна подпись: горящие ПТФ, затем ПТФ-стоп, затем автостопы. Выключенное подписи не даёт. */
    fun feature(fogLamp: Boolean?, fogNote: String?, autoNote: String?): String? =
        if (fogLamp == true) "ПТФ: горят" else fogNote?.ifBlank { null } ?: autoNote?.ifBlank { null }
}
