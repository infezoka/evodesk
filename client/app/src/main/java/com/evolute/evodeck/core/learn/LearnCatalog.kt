package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.DoorSignals
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.CarPropTransport
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import com.evolute.evodeck.core.seat.SeatChannel
import com.evolute.evodeck.core.seat.SeatZone
import com.evolute.evodeck.core.steering.SteeringHeat
import com.evolute.evodeck.scenario.ScenarioFeatures

/*
 * «Обучение действиям» (docs/FIRMWARE-COMPAT.md). Чистая логика без Android. Обучение только читает
 * свойства машины. Пишет один класс — [CommandCheck], отдельной кнопкой и только для [WriteAllow];
 * [com.evolute.evodeck.core.compat.WriteGate] не открывает никто.
 */

/** Тип и зона, зашитые в номер свойства (VehiclePropertyType, биты 16…23). */
object PropId {
    private val KEY = Regex("0x[0-9a-f]{8}(@-?\\d{1,10})?")

    /** `0x21400451` или `0x21400451@4` (зона не 0). */
    fun valid(key: String): Boolean = KEY.matches(key)

    fun base(key: String): String = key.substringBefore('@')

    fun area(key: String): Int = key.substringAfter('@', "0").toInt()

    private fun bits(key: String): Int? =
        base(key).removePrefix("0x").toLongOrNull(16)?.let { ((it shr 16) and 0xff).toInt() }

    fun type(key: String): String = when (bits(key)) {
        0x10 -> "STRING"
        0x20 -> "BOOLEAN"
        0x40 -> "INT32"
        0x41 -> "INT32_VEC"
        0x50 -> "INT64"
        0x51 -> "INT64_VEC"
        0x60 -> "FLOAT"
        0x61 -> "FLOAT_VEC"
        0x70 -> "BYTES"
        0xe0 -> "MIXED"
        else -> "?"
    }

    /** Другой тип — другой формат значения: такой номер вместо нашего не годится. */
    fun sameType(a: String, b: String): Boolean = bits(a) != null && bits(a) == bits(b)
}

enum class LearnGroup(val title: String) {
    DRIVE("Движение"), LIGHT("Свет"), AMBIENT("Подсветка салона"), GLASS("Стёкла и зеркала"),
    SEAT("Сиденья и руль"), CLIMATE("Климат"), BODY("Кузов"), CUSTOM("Другое")
}

/**
 * Действие, которому можно обучить. [readId] — сигнал состояния в проверенной прошивке (null — ещё не найден),
 * [writeId] — команда (идёт в файл только как кандидат), [adapterKey] — ключ штатного адаптера, если команда идёт
 * через него. [hint] — на что обычно похоже имя сигнала: поднимает строку в списке, но ничего не выбирает.
 * [positions] — подписи положений; больше одной — функция многопозиционная. [newName] — имя сигнала, который есть
 * только в новых прошивках: номера в проверенной у него нет, ждём его только там, где имя нашлось.
 * [noSignal] — почему снимки свойств эту функцию не увидят; такой функции не обучаем.
 */
data class LearnAction(
    val id: String,
    val group: LearnGroup,
    val title: String,
    val how: String,
    val readId: String? = null,
    val writeId: String? = null,
    val adapterKey: String? = null,
    val hint: String = "",
    val positions: List<String> = listOf(ON),
    val newName: String? = null,
    val noSignal: String? = null
) {
    val readName: String? get() = if (readId != null) ReferenceNames.NAMES[readId] else newName
    val writeName: String? get() = writeId?.let { ReferenceNames.ALL[it] }
    val multi: Boolean get() = positions.size > 1

    private val hintRe by lazy { Regex(hint) }
    fun hinted(name: String?): Boolean =
        name != null && hint.isNotEmpty() && PropTables.aliases(name).any { hintRe.containsMatchIn(it) }

    /** Почему на прошивке с таблицей [names] обучать нечему; null — можно. Таблицы нет — судим только по [noSignal]. */
    fun blocked(names: Map<String, String>): String? = noSignal
        ?: "в этой прошивке сигнала $newName нет".takeIf { newName != null && names.isNotEmpty() && LearnNames.expected(this, names) == null }

    /** Подпись положения с номером [n]; своя — если заготовленные кончились. */
    fun label(n: Int): String = positions.getOrNull(n) ?: "положение ${n + 1}"

    companion object {
        const val ON = "включено"
    }
}

object LearnCatalog {
    private const val TOGGLE = "выключено перед началом; включить штатной кнопкой, затем выключить"
    private const val MOVE = "закрыто перед началом; открыть, затем закрыть"
    private const val MODES = "перебрать положения по одному, в конце вернуть исходное"
    private val LEVELS = listOf("1", "2", "3")

    private const val NOT_IN_FIRMWARE = "в прошивке нет сигнала чтения"
    /** Состояние подсветки F515 — ключи `Settings.Global`, а не свойства машины. */
    private fun inSettings(key: String) = "хранится в настройках ГУ ($key), а не в сигналах машины"

    private val DRIVE = listOf(
        LearnAction("drive.mode", LearnGroup.DRIVE, "Режим езды",
            "$MODES; «мокро» бывает только на 4WD, нет в меню — не отмечайте", "0x2140015b",
            hint = "DRIVE_?MODE|DRV_?MODE|DRIVING_?MODE",
            positions = listOf("Эко", "Комфорт", "Спорт", "Снег", "Мокро (только 4WD, гипотеза)")),
        LearnAction("drive.power", LearnGroup.DRIVE, "Режим тяги", MODES, "0x2140015c",
            hint = "VEHICLE_?MODE|ENERGY_?MODE|HEV|EV_?MODE|HYBRID",
            positions = listOf("Только электро", "Приоритет электро", "Авто", "Приоритет топлива")),
        LearnAction("drive.regen", LearnGroup.DRIVE, "Сила рекуперации", MODES, "0x2140015f",
            hint = "REGEN|RECUP|RECOVER|ENERGY_?BACK|ENERGYFEED", positions = listOf("слабая", "средняя", "сильная")),
        LearnAction("drive.one_pedal", LearnGroup.DRIVE, "Режим одной педали", TOGGLE,
            hint = "ONE_?PEDAL|SINGLE_?PEDAL", noSignal = NOT_IN_FIRMWARE),
        LearnAction("drive.steering", LearnGroup.DRIVE, "Усилие руля", MODES, "0x2140017e",
            hint = "EPS_?MODE|STEER\\w*MODE|EPSASSIST", positions = listOf("лёгкое", "обычное", "спорт")),
        LearnAction("drive.auto_hold", LearnGroup.DRIVE, "Auto Hold", TOGGLE, "0x214001b3", hint = "AUTO_?HOLD|AVH"),
        LearnAction("drive.target_soc", LearnGroup.DRIVE, "Целевой заряд",
            "запомнить значение в штатном меню; поставить другое, затем вернуть прежнее",
            hint = "REVTARGETSOC", positions = listOf("другое значение"), newName = "VCU_REVTARGETSOC")
    )

    private val LIGHT = listOf(
        LearnAction("light.position", LearnGroup.LIGHT, "Габариты", TOGGLE, "0x21400449",
            hint = "SMALL_?L(IGHT|AMP)|POSITION_?L|PARK_?L|SIDE_?L|CLEARANCE"),
        LearnAction("light.low_beam", LearnGroup.LIGHT, "Ближний свет", TOGGLE, VehicleGateway.LOW_BEAM_ID),
        LearnAction("light.high_beam", LearnGroup.LIGHT, "Дальний свет", TOGGLE, "0x2140043d", hint = "HIGH_?BEAM"),
        LearnAction("light.auto", LearnGroup.LIGHT, "Автоматический свет",
            "другой режим перед началом; выбрать AUTO, затем вернуть", VehicleGateway.AUTO_LIGHT_ID),
        LearnAction("light.rear_fog", LearnGroup.LIGHT, "Задние ПТФ",
            "нужен включённый ближний свет; ПТФ выключены перед началом, включить, затем выключить",
            VehicleGateway.FOG_STATUS_ID, VehicleGateway.FOG_REQUEST_ID),
        LearnAction("light.front_fog", LearnGroup.LIGHT, "Передние ПТФ", TOGGLE, "0x2140044d", hint = "FRONT_?FOG|FRT_?FOG"),
        LearnAction("light.hazard", LearnGroup.LIGHT, "Аварийная сигнализация", TOGGLE, "0x21400461", hint = "HAZARD|EMERGENCY_?L"),
        LearnAction("light.height", LearnGroup.LIGHT, "Высота фар", MODES, "0x21400483",
            hint = "BEAM\\w*HEIGHT|L(IGHT|AMP|EVEL)\\w*(HEIGHT|LEVEL)|HEIGHT\\w*L(IGHT|AMP)", positions = listOf("0") + LEVELS),
        LearnAction("light.reading", LearnGroup.LIGHT, "Свет в салоне", TOGGLE,
            hint = "DOME|READ\\w*L(IGHT|AMP)|ROOF_?L(IGHT|AMP)", noSignal = NOT_IN_FIRMWARE)
    )

    private const val ALC = "ALC|AMBIENT|ATMOSPHERE|COLORSET"
    private val AMBIENT = listOf(
        LearnAction("ambient.power", LearnGroup.AMBIENT, "Атмосферная подсветка", TOGGLE, hint = ALC,
            noSignal = inSettings("key_amb_ivi_memory_on_off")),
        LearnAction("ambient.color", LearnGroup.AMBIENT, "Цвет подсветки", MODES, hint = ALC,
            positions = listOf("красный", "зелёный", "синий"), noSignal = inSettings("setting_custom_color_index")),
        LearnAction("ambient.brightness", LearnGroup.AMBIENT, "Яркость подсветки", MODES, hint = ALC,
            positions = listOf("минимум", "середина", "максимум"), noSignal = inSettings("key_amb_ivi_memory_bright")),
        LearnAction("ambient.mode", LearnGroup.AMBIENT, "Режим подсветки", MODES, hint = ALC,
            positions = listOf("режим 1", "режим 2", "режим 3"), noSignal = inSettings("key_amb_ivi_memory_mode"))
    )

    private val GLASS = listOf(
        LearnAction("glass.rear_heat", LearnGroup.GLASS, "Обогрев заднего стекла и зеркал", TOGGLE,
            ClimateSignals.REAR_DEFROST, CarPropTransport.REAR_DEFROST_KEY),
        LearnAction("glass.front_defrost", LearnGroup.GLASS, "Обдув лобового стекла", TOGGLE,
            ClimateSignals.DEFROST, CarPropTransport.DEFROST),
        LearnAction("glass.front_heat", LearnGroup.GLASS, "Электрообогрев лобового стекла", TOGGLE,
            hint = "AC_FRONTWIND\\w*HEAT|WINDSH\\w*HEAT|FRONT\\w*HEAT\\w*GLASS|FRTWIN\\w*HEAT", newName = "AC_FRONTWINDHEATESTS"),
        LearnAction("glass.mirror_fold", LearnGroup.GLASS, "Складывание зеркал",
            "зеркала разложены; сложить кнопкой, затем разложить; настройку автоскладывания не менять", "0x21400451",
            // FLOD — опечатка самой прошивки. MIRRORELECFOLD — настройка автоскладывания, сюда попадать не должна.
            hint = "MIRROR_?(FLOD|FOLD)"),
        LearnAction("glass.wipers", LearnGroup.GLASS, "Дворники", TOGGLE, "0x2140017a", hint = "WIPER"),
        LearnAction("glass.rain_auto", LearnGroup.GLASS, "Автодворники (датчик дождя)", TOGGLE, "0x2140043b",
            hint = "AUTO\\w*(RAIN|WIP)|RAIN\\w*AUTO|RAIN\\w*SENS")
    )

    private val SEATS = SeatZone.entries.flatMap { z ->
        val where = when (z) {
            SeatZone.DRIVER -> "водитель"
            SeatZone.PASSENGER -> "пассажир"
            SeatZone.REAR_LEFT -> "сзади слева"
            SeatZone.REAR_RIGHT -> "сзади справа"
        }
        SeatChannel.values().map { c ->
            val heat = c == SeatChannel.HEAT
            LearnAction(
                "seat.${if (heat) "heat" else "vent"}.${z.code}", LearnGroup.SEAT,
                "${if (heat) "Подогрев" else "Вентиляция"}: $where",
                "выключено перед началом; перебрать ступени штатной кнопкой, затем выключить",
                z.statusId(c), z.id(c), positions = LEVELS
            )
        }
    } + LearnAction("steering.heat", LearnGroup.SEAT, "Обогрев руля",
        "выключен перед началом; перебрать ступени, затем выключить",
        SteeringHeat.STATUS_ID, SteeringHeat.COMMAND_ID, positions = LEVELS)

    private val CLIMATE = listOf(
        LearnAction("climate.power", LearnGroup.CLIMATE, "Климат: питание", TOGGLE,
            ClimateSignals.POWER, CarPropTransport.POWER_KEY),
        LearnAction("climate.auto", LearnGroup.CLIMATE, "Климат: AUTO", TOGGLE,
            ClimateSignals.AUTO, CarPropTransport.AUTO_KEY),
        LearnAction("climate.ac", LearnGroup.CLIMATE, "Климат: A/C", TOGGLE,
            ClimateSignals.AC_IND, CarPropTransport.AC_KEY),
        LearnAction("climate.recirc", LearnGroup.CLIMATE, "Климат: рециркуляция", TOGGLE,
            ClimateSignals.RECIRC, CarPropTransport.AIRLET_KEY),
        LearnAction("climate.airflow", LearnGroup.CLIMATE, "Климат: направление обдува",
            "AUTO выключен; $MODES", ClimateSignals.AIRFLOW_RAW, CarPropTransport.MODE_KEY,
            positions = listOf("лицо", "лицо и ноги", "ноги")),
        LearnAction("climate.fan", LearnGroup.CLIMATE, "Климат: скорость вентилятора",
            "AUTO выключен, скорость 1; поставить 3, затем 5, в конце вернуть 1",
            ClimateSignals.BLOWER_RAW, CarPropTransport.FAN_UP, positions = listOf("скорость 3", "скорость 5")),
        LearnAction("climate.temp", LearnGroup.CLIMATE, "Климат: уставка водителя",
            "поставить 22 °C перед началом; изменить на 24, затем вернуть 22", ClimateSignals.TARGET_FL, "0x21600285",
            positions = listOf("24 °C")),
        LearnAction("climate.temp_pass", LearnGroup.CLIMATE, "Климат: уставка пассажира",
            "поставить 22 °C перед началом; изменить на 24, затем вернуть 22", "0x216004b3", "0x21600284",
            hint = "LEFTZONETEMP|PASS\\w*TEMP", positions = listOf("24 °C")),
        LearnAction("climate.sync", LearnGroup.CLIMATE, "Климат: синхронизация зон", TOGGLE, "0x214004bd", hint = "SYNC|DUAL")
    )

    private val BODY = DoorSignals.DOOR_CANDIDATES.map {
        LearnAction("body.door.${it.id.takeLast(1)}", LearnGroup.BODY, "Дверь: ${it.note.substringBefore(';')}", MOVE, it.id)
    } + listOf(
        LearnAction("body.trunk", LearnGroup.BODY, "Багажник", MOVE, DoorSignals.TRUNK_CANDIDATES.first().id,
            hint = "TAILGATE|TRUNK|PLG"),
        LearnAction("body.hood", LearnGroup.BODY, "Капот", MOVE, DoorSignals.FRUNK_CANDIDATES.first().id),
        LearnAction("body.fuel_cap", LearnGroup.BODY, "Лючок топливного бака", MOVE, "0x21400466", hint = "FUEL\\w*(CAP|LID|DOOR|PORT)"),
        LearnAction("body.charge_port", LearnGroup.BODY, "Лючок зарядки", MOVE, "0x2140286f",
            hint = "CH(AR|R)?GE?\\w*(CAP|LID|DOOR|PORT|COVER)"),
        LearnAction("body.lock", LearnGroup.BODY, "Замок дверей",
            "двери закрыты и не заперты; запереть кнопкой в салоне, затем отпереть", "0x2140045a"),
        LearnAction("body.child_lock", LearnGroup.BODY, "Детский замок", TOGGLE, hint = "CHILD", noSignal = NOT_IN_FIRMWARE),
        LearnAction("body.sunroof", LearnGroup.BODY, "Люк", MOVE, ScenarioFeatures.SUNROOF_STATUS_ID,
            adapterKey = ScenarioFeatures.ROOF_POSITION_KEY),
        LearnAction("body.sunshade", LearnGroup.BODY, "Шторка люка", MOVE, "0x21400471",
            adapterKey = ScenarioFeatures.SUNSHADE_OPEN_KEY, hint = "SHADE|SHADER"),
        LearnAction("body.window.fl", LearnGroup.BODY, "Окно: переднее левое", MOVE, "0x21400453", "0x21400289"),
        LearnAction("body.window.fr", LearnGroup.BODY, "Окно: переднее правое", MOVE, "0x21400454", "0x2140028a"),
        LearnAction("body.window.rl", LearnGroup.BODY, "Окно: заднее левое", MOVE, "0x21400456", "0x2140028b"),
        LearnAction("body.window.rr", LearnGroup.BODY, "Окно: заднее правое", MOVE, "0x21400457", "0x2140028c")
    )

    val ALL: List<LearnAction> = DRIVE + LIGHT + AMBIENT + GLASS + SEATS + CLIMATE + BODY

    /** Функции, которым на прошивке с таблицей [names] учить нечему: действие → причина. */
    fun blocked(names: Map<String, String>): Map<String, String> =
        ALL.mapNotNull { a -> a.blocked(names)?.let { a.id to it } }.toMap()

    fun byId(id: String): LearnAction? = ALL.firstOrNull { it.id == id }

    const val CUSTOM = "custom."

    /** Функция, которой в списке нет: одинаковое название — одно и то же действие. null — пустое название. */
    fun custom(title: String): LearnAction? {
        val t = title.trim().replace(Regex("\\s+"), " ").take(60)
        if (t.isEmpty()) return null
        val code = java.security.MessageDigest.getInstance("SHA-256").digest(t.lowercase().toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
        return LearnAction(CUSTOM + code, LearnGroup.CUSTOM, t, MODES, positions = listOf(LearnAction.ON, "положение 2"))
    }
}
