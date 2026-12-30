package com.evolute.evodeck.core.adas

/**
 * Предупреждение помощников водителя, которое рисует приборка: первый байт PPS-объекта `VehicleAdasWarn`, он же свойство
 * `LAMP_ACC_WARN_ID`. Код → номер → смысл взяты из таблиц прошивки SW2.29.C (internal ADAS notes), слова наши. Код
 * ставит MCU; EvoDeck его только читает.
 */
data class AdasWarn(val code: Int, val id: Int, val kind: Kind, val text: String) {

    enum class Kind { COLLISION, TAKE_OVER, REAR, UNAVAILABLE, INFO }

    companion object {
        /** Свойство с кодом; второй байт объекта (`sub`) в Android не приходит, смысла он не меняет. */
        const val ID = "0x214028de"

        /** «Предупреждений нет»: на машине 20.12.2026 в покое 255. */
        const val NONE = 0xff

        val ALL: List<AdasWarn> = listOf(
            AdasWarn(0x07, 33, Kind.COLLISION, "риск столкновения"),
            AdasWarn(0x08, 32, Kind.COLLISION, "экстренное торможение"),
            AdasWarn(0x09, 24, Kind.TAKE_OVER, "возьмите управление"),
            AdasWarn(0x0b, 14, Kind.TAKE_OVER, "удержание в полосе выключено, возьмите управление"),
            AdasWarn(0x14, 8, Kind.TAKE_OVER, "приготовьтесь взять управление"),
            AdasWarn(0x15, 9, Kind.TAKE_OVER, "приготовьтесь взять управление"),
            AdasWarn(0x16, 10, Kind.TAKE_OVER, "приготовьтесь взять управление"),
            AdasWarn(0x17, 11, Kind.TAKE_OVER, "приготовьтесь взять управление"),
            AdasWarn(0x18, 21, Kind.TAKE_OVER, "удержание в полосе выключено, возьмите управление"),
            AdasWarn(0x19, 20, Kind.TAKE_OVER, "возьмите управление"),
            AdasWarn(0x1a, 18, Kind.TAKE_OVER, "держите руль"),
            AdasWarn(0x26, 42, Kind.TAKE_OVER, "низкий заряд, возьмите управление"),
            AdasWarn(0x2e, 53, Kind.REAR, "машина сзади слева"),
            AdasWarn(0x2f, 54, Kind.REAR, "машина сзади справа"),
            AdasWarn(0x01, 35, Kind.UNAVAILABLE, "помощь водителю недоступна"),
            AdasWarn(0x02, 37, Kind.UNAVAILABLE, "автоторможение недоступно"),
            AdasWarn(0x03, 5, Kind.UNAVAILABLE, "удержание в полосе недоступно"),
            AdasWarn(0x04, 2, Kind.UNAVAILABLE, "контроль наезда сзади недоступен"),
            AdasWarn(0x05, 3, Kind.UNAVAILABLE, "контроль наезда сзади плохо видит"),
            AdasWarn(0x06, 38, Kind.UNAVAILABLE, "контроль поперечного движения спереди недоступен"),
            AdasWarn(0x2b, 50, Kind.UNAVAILABLE, "помощь водителю недоступна"),
            AdasWarn(0x30, 55, Kind.UNAVAILABLE, "передняя камера закрыта или грязная"),
            AdasWarn(0x0a, 17, Kind.INFO, "удержание в полосе выключено в настройках"),
            AdasWarn(0x0c, 27, Kind.INFO, "пристегните ремень"),
            AdasWarn(0x0d, 25, Kind.INFO, "в положении P помощь не включается"),
            AdasWarn(0x0e, 30, Kind.INFO, "нужно положение D"),
            AdasWarn(0x0f, 13, Kind.INFO, "удержание в полосе: условия не выполнены"),
            AdasWarn(0x10, 26, Kind.INFO, "адаптивный круиз: условия не выполнены"),
            AdasWarn(0x11, 15, Kind.INFO, "удержание в полосе закончилось"),
            AdasWarn(0x12, 28, Kind.INFO, "адаптивный круиз закончился"),
            AdasWarn(0x13, 16, Kind.INFO, "удержание в полосе приостановлено"),
            AdasWarn(0x1b, 48, Kind.INFO, "удержание в полосе включено"),
            AdasWarn(0x1c, 7, Kind.INFO, "адаптивный круиз включён, ищет полосу"),
            AdasWarn(0x1d, 12, Kind.INFO, "адаптивный круиз включён, полосу не держит"),
            AdasWarn(0x1e, 49, Kind.INFO, "адаптивный круиз включён"),
            AdasWarn(0x1f, 31, Kind.INFO, "машина впереди поехала"),
            AdasWarn(0x20, 29, Kind.INFO, "нажмите газ, чтобы тронуться"),
            AdasWarn(0x21, 23, Kind.INFO, "водитель ускоряется сам"),
            AdasWarn(0x22, 1, Kind.INFO, "карта на весь экран при помощи водителю недоступна"),
            AdasWarn(0x24, 40, Kind.INFO, "приватный режим включён"),
            AdasWarn(0x25, 41, Kind.INFO, "приватный режим выключен"),
            AdasWarn(0x27, 43, Kind.INFO, "сейчас полосу не сменить"),
            AdasWarn(0x28, 44, Kind.INFO, "ждёт смены полосы"),
            AdasWarn(0x29, 45, Kind.INFO, "меняется режим езды, помощь включите позже"),
            AdasWarn(0x2a, 47, Kind.INFO, "нажмите газ, чтобы тронуться"),
            AdasWarn(0x2c, 51, Kind.INFO, "перестраивается влево"),
            AdasWarn(0x2d, 52, Kind.INFO, "перестраивается вправо")
        )

        private val BY_CODE = ALL.associateBy { it.code }

        fun of(code: Int): AdasWarn? = BY_CODE[code]

        /** Байт из числа; дробь, NaN и всё вне 0…255 — «нет данных». */
        fun byte(raw: Double?): Int? = raw?.takeIf { it in 0.0..255.0 && it == Math.rint(it) }?.toInt()

        /** 0 в таблице прошивки не занят и предупреждением тоже не считается. */
        fun none(code: Int): Boolean = code == NONE || code == 0

        fun describe(code: Int?): String = when {
            code == null -> "нет данных"
            none(code) -> "предупреждений нет"
            else -> "${of(code)?.text ?: "незнакомое предупреждение"} (код ${"%02x".format(code)})"
        }
    }
}
