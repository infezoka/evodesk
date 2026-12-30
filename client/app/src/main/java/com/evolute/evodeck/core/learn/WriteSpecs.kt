package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.CarPropTransport
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.seat.SeatChannel
import com.evolute.evodeck.core.seat.SeatZone
import com.evolute.evodeck.core.steering.SteeringHeat

/** Как команда действует на машину: от этого зависят проверка, возврат и строка демону. */
enum class WriteKind {
    /** Свойство хранит уровень: пишем число, выключаем числом [WriteSpec.off]. */
    LEVELS,
    /** Клавиша-переключатель: 1 → пауза → 0. Повтор переключает обратно, поэтому возврат — только по прочитанному. */
    KEY,
    /** Код режима: код → пауза → 0. */
    MODE,
    /** Пара клавиш «больше» и «меньше». */
    STEPS,
    /** Уставка: пишем то же число, которое потом читаем. */
    SETPOINT
}

/** Кто пишет: мост ПТФ (`EvoCar serve`) или демон климата. */
enum class WriteVia { FOG_BRIDGE, HVAC_DAEMON }

/** Без чего функция не включится: сигнал [id] (номер проверенной прошивки) равен [value], null — не равен нулю. */
data class Need(val id: String, val value: Double?, val text: String)

/**
 * Действие, для которого разрешена запись по обучению. Номер команды сюда не вводят: [refId] — команда проверенной прошивки,
 * а номер в этой машине находится по имени [name] среди свойств только для записи (access=2) того же типа.
 *
 * [values] — значения команды по положениям [LearnAction.positions], [off] — «выключить». [own] — часть имени, которая относится
 * к самой функции (`KEY`, `SEAT`): остаток имени проверяется по [WriteAllow.FORBIDDEN]. [companions] — сигналы, которые меняются
 * вместе с функцией. [sameOff] — разные значения чтения, которые все значат «выключено». [other4wd] — на полном приводе штатная
 * система управляет функцией другой командой (названа здесь): нашу там не предлагаем и не применяем.
 */
data class WriteSpec(
    val action: String,
    val refId: String,
    val kind: WriteKind,
    val values: List<Int>,
    val off: Int,
    val name: Regex,
    val own: Regex? = null,
    val companions: Set<String> = emptySet(),
    val needs: List<Need> = emptyList(),
    val via: WriteVia = WriteVia.HVAC_DAEMON,
    /** Клавиша «меньше» у [WriteKind.STEPS]. */
    val downId: String? = null,
    val sameOff: Set<Double> = emptySet(),
    val note: String = "",
    val other4wd: String? = null
) {
    val type: String get() = PropId.type(refId)

    /** Климатические клавиши трогают соседние режимы климата: за ними следим отдельно ([Sensitive]). */
    val climate: Boolean get() = action.startsWith("climate.") || action.startsWith("glass.")
}

/**
 * Белый список. Всё, чего здесь нет, по обучению не пишется никогда: двери, замки, окна, люк, багажник, питание и тяга, тормоза,
 * зарядка и прочее. Дворники и датчик дождя тоже: своей команды у EvoDeck для них нет, значения `IVI_AUTOWIPER_GEAR` и соседей
 * не известны, а щётка по сухому стеклу — не то, что можно «проверить и вернуть».
 */
object WriteAllow {
    private const val HU = "^(IVI|HU)_"
    private const val TAIL = "(REQ|SET|SW|CMD|LEVEL|LV|LVREQ)?$"
    private const val SETPOINT = "(DRIVER|DRV|PASS(ENGER)?)TEMPC?SET"
    private val KEY = Regex("KEY$")

    private val POWER = Need(ClimateSignals.POWER, 1.0, "включите климат")
    private val MANUAL = Need(ClimateSignals.AUTO, 0.0, "выключите AUTO климата: иначе он сам меняет режимы во время проверки")
    private val HV = Need(ClimateSignals.HV_STATE, 1.0, "заведите автомобиль: без высокого напряжения подогрев и вентиляция не включаются")

    private const val KEY_NOTE = "Клавиша-переключатель: нажмём, сверим сигнал и нажмём ещё раз. Соседние режимы климата могут остаться другими — поправьте их штатной панелью."

    private val SEATS = SeatZone.entries.flatMap { z ->
        val who = when (z) {
            SeatZone.DRIVER -> "(DRIVER|DRV)"
            SeatZone.PASSENGER -> "PASS(ENGER)?"
            SeatZone.REAR_LEFT -> "RL"
            SeatZone.REAR_RIGHT -> "RR"
        }
        SeatChannel.values().map { c ->
            val heat = c == SeatChannel.HEAT
            WriteSpec(
                "seat.${if (heat) "heat" else "vent"}.${z.code}", z.id(c), WriteKind.LEVELS, listOf(1, 2, 3), 0,
                // Только голосовые: их «выключить» — 0, проверено на машине. У IVI_…HEATREQ и …VENTREQ штатный адаптер выключает
                // числом 4: наш 0 оставил бы подогрев включённым, а 4 таблица демона не пропустит.
                Regex("${HU}VOICECTRL$who(SEAT)?${if (heat) "HEAT" else "VENT"}$TAIL"), own = Regex("SEAT"),
                needs = listOf(
                    HV, Need(
                        z.statusId(if (heat) SeatChannel.VENT else SeatChannel.HEAT), 0.0,
                        if (heat) "выключите вентиляцию этого сиденья" else "выключите подогрев этого сиденья"
                    )
                )
            )
        }
    }

    private fun key(action: String, ref: String, name: String, companions: Set<String> = emptySet(), vararg needs: Need) =
        WriteSpec(action, ref, WriteKind.KEY, listOf(1), 1, Regex("$HU$name$"), KEY, companions, needs.toList(), note = KEY_NOTE)

    val ALL: List<WriteSpec> = listOf(
        WriteSpec(
            "light.rear_fog", VehicleGateway.FOG_REQUEST_ID, WriteKind.LEVELS, listOf(1), 2,
            Regex("(REAR|RR|RFOG).*FOG|FOG.*REAR|RFOG"),
            companions = setOf("BCM_REARFOGLAMPSTATUS", "LAMP_FOGLIGHTREAR", "BCM_FOGLIGHTSWITCHSTATUS"),
            needs = listOf(Need(VehicleGateway.LOW_BEAM_ID, null, "включите ближний свет: без него задние ПТФ не горят")),
            via = WriteVia.FOG_BRIDGE
        )
    ) + SEATS + listOf(
        WriteSpec(
            "steering.heat", SteeringHeat.COMMAND_ID, WriteKind.LEVELS, listOf(1, 2, 3), SteeringHeat.OFF_RAW,
            Regex("$HU(VOICECTRL)?STEE?R+ING_?WHEE?LHEAT$TAIL"), own = Regex("STEE?R+ING"),
            needs = listOf(HV), sameOff = setOf(0.0, SteeringHeat.OFF_RAW.toDouble())
        ),
        key("climate.power", CarPropTransport.POWER_KEY, "(OFF|(HVAC|AC)(OFF|ONOFF))KEY",
            setOf("AC_AUTOMODE", "AC_ACINDICATOR", "AC_AIRLETMODE", "AC_DEFROSTMODE")),
        key("climate.auto", CarPropTransport.AUTO_KEY, "(HVAC|AC)?AUTO(MODE)?KEY",
            setOf("AC_ACINDICATOR", "AC_AIRLETMODE", "AC_DEFROSTMODE"), POWER),
        key("climate.ac", CarPropTransport.AC_KEY, "AC(SW)?KEY", emptySet(), POWER, MANUAL),
        // Полный привод: в IVI_AIRLETKEY пишут номер режима 1…3, второе нажатие его не отменяет.
        key("climate.recirc", CarPropTransport.AIRLET_KEY, "(AIR(IN)?LET|RECIRC(ULATION|LE)?)(MODE)?KEY", emptySet(), MANUAL)
            .copy(other4wd = "номером режима в IVI_AIRLETKEY, а не нажатием"),
        WriteSpec(
            "climate.airflow", CarPropTransport.MODE_KEY, WriteKind.MODE, listOf(1, 3, 5), 0,
            Regex("${HU}AIRDIS(TRIBUTE|TRBUTE)?MODEKEY$"), KEY, needs = listOf(POWER, MANUAL), other4wd = "командой IVI_HVACMODEREQ"
        ),
        WriteSpec(
            "climate.fan", CarPropTransport.FAN_UP, WriteKind.STEPS, listOf(1), 1,
            Regex("$HU(BLOWER|FAN)(SPEED|SPD)?UPKEY$"), KEY, needs = listOf(POWER, MANUAL), downId = CarPropTransport.FAN_DOWN,
            other4wd = "командой IVI_HVACBLOWLVREQ"
        ),
        // Штатный адаптер на F515 ставит уставку водителя через IVI_PASSENGERTEMPCSET, на полном приводе — через IVI_DRIVERTEMPCSET:
        // имя зоны не доказывает ничего, поэтому обе команды — кандидаты, а чья она, покажет проверка по сигналу своей зоны.
        WriteSpec(
            "climate.temp", CarPropTransport.map("ID_HVAC_TEMP_FL")!!.id, WriteKind.SETPOINT, emptyList(), 0,
            Regex("$HU(VOICESETRIGHTZONETEMP|$SETPOINT)$"), needs = listOf(POWER)
        ),
        WriteSpec(
            "climate.temp_pass", CarPropTransport.map("ID_HVAC_TEMP_FR")!!.id, WriteKind.SETPOINT, emptyList(), 0,
            Regex("$HU(VOICESETLEFTZONETEMP|$SETPOINT)$"), needs = listOf(POWER)
        ),
        // Полный привод читает AC_REARDEFROSTSTS, а AC_REARDEFROSTREQ меняется вместе с ним: это та же функция, а не постороннее.
        key("glass.rear_heat", CarPropTransport.REAR_DEFROST_KEY, "REARDEFROSTKEY",
            setOf("BCM_REARDEFROSTSTS", "BCM_REARDEFROSTSTSVALID", "AC_REARDEFROSTREQ", "AC_REARDEFROSTSTS")),
        key("glass.front_defrost", CarPropTransport.DEFROST, "DEFROSTKEY",
            setOf("AC_AUTOMODE", "AC_ACINDICATOR", "AC_AIRLETMODE"), POWER, MANUAL)
    )

    fun of(action: String): WriteSpec? = ALL.firstOrNull { it.action == action }

    /** Действие, чья известная команда — [refId]; клавиша «меньше» относится к той же функции. */
    fun byRef(refId: String): WriteSpec? = ALL.firstOrNull { it.refId == refId || it.downId == refId }

    /** Узлы, к которым запись по обучению не подпускаем. Проверяется остаток имени без [WriteSpec.own]. */
    val FORBIDDEN = Regex(
        "DOOR|WIN|LOCK|ROOF|SHADE|TAILGATE|TRUNK|HOOD|PLG|POWER|DRIVEMODE|VEHICLEMODE|ENERGY|REGEN|BRAKE|EPB|ESP|EPS|STEER|" +
            "CHARGE|CHG|BMS|OBC|DISCHG|FUEL|AIRBAG|SRS|ABM|BELT|PEPS|KEY|GEAR|MOTOR|ENGINE|VCU|ACC_|AEB|MIRROR|SEAT|FRONT|WIPER|REPAIR"
    )

    fun forbidden(spec: WriteSpec, alias: String): Boolean =
        FORBIDDEN.containsMatchIn(if (spec.own == null) alias else spec.own.replace(alias, ""))
}
