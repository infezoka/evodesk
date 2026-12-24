package com.evolute.evodeck.core.wheel

import android.content.Context
import com.evolute.evodeck.core.climate.Airflow
import com.evolute.evodeck.core.climate.ClimateCommand
import com.evolute.evodeck.core.climate.ClimateCommands
import com.evolute.evodeck.core.climate.ClimateControl
import com.evolute.evodeck.core.climate.ClimateLimits
import com.evolute.evodeck.core.climate.ClimateMath
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.climate.ClimateState
import com.evolute.evodeck.core.climate.ClimateTuning

/**
 * Климат для кнопок руля. Никаких прямых записей: команды строятся только через
 * `core/climate` ([ClimateCommands]) и отправляются через `ClimateController`,
 * который сам проверяет подтверждение владельца, свежесть снимка и частоту.
 *
 * Действие — это шаг относительно текущего снимка: температура ±0,5 °C,
 * вентилятор ±1 ступень, следующий режим обдува, переключатели. Если сигнал
 * неизвестен, шагать не от чего — команда не отправляется (в журнал пишется
 * причина).
 */
object WheelClimate {

    /** У действия нет подтверждённой команды F515 (забор воздуха). */
    const val NO_COMMAND = "нет подтверждённой команды F515"

    fun control(action: WheelAction): ClimateControl? = action.climate

    /** Команда для действия; null — шагать не от чего или действие не климат. */
    fun command(
        action: WheelAction,
        state: ClimateState,
        tuning: ClimateTuning = ClimateTuning()
    ): ClimateCommand? = when (action) {
        WheelAction.CLIMATE_TEMP_UP -> tempStep(state, +1, tuning)
        WheelAction.CLIMATE_TEMP_DOWN -> tempStep(state, -1, tuning)
        WheelAction.CLIMATE_FAN_UP ->
            fanStep(state.fan, up = true)?.let(ClimateCommands::fan)
        WheelAction.CLIMATE_FAN_DOWN ->
            fanStep(state.fan, up = false)?.let(ClimateCommands::fan)
        WheelAction.CLIMATE_AIRFLOW_NEXT ->
            state.airflow?.let { ClimateCommands.airflow(it.next()) }
        WheelAction.CLIMATE_DEFROST ->
            state.defrost?.let { ClimateCommands.defrost(state, !it) }
        WheelAction.CLIMATE_AUTO -> ClimateCommands.autoOn(state)
        WheelAction.CLIMATE_AC -> state.ac?.let { ClimateCommands.ac(state, !it) }
        // Забор воздуха: клавиша IVI_AIRLETKEY, статус 0x214004b8 (проверено 2026-12-12).
        WheelAction.CLIMATE_RECIRC -> state.recirc?.let { ClimateCommands.recirc(state, !it) }
        else -> null
    }

    /** Шаг от уставки, которую видит человек, как на карточке; в HVAC — со сдвигом [tuning]. */
    private fun tempStep(state: ClimateState, dir: Int, tuning: ClimateTuning): ClimateCommand? =
        ClimateMath.step(state.targetTemp?.let { tuning.display(it) }, dir)
            ?.let { tuning.wire(it) }?.let(ClimateCommands::temp)

    /**
     * Ступень вентилятора для шага рулём. По кругу (минимум → максимум и
     * обратно), потому что зажатая кнопка не должна «упираться» навсегда.
     */
    fun fanStep(current: Int?, up: Boolean): Int? {
        current ?: return null
        if (up) return if (current >= ClimateLimits.FAN_MAX) ClimateLimits.FAN_MIN else current + 1
        return if (current <= ClimateLimits.FAN_MIN) ClimateLimits.FAN_MAX else current - 1
    }

    /** Подпись для журнала: что именно отправлено. */
    fun describe(command: ClimateCommand?): String = command?.let { "${it.control.label} = ${it.value}" }
        ?: "нет команды (неизвестен текущий режим)"

    /**
     * Снимок климата для команды с руля: время получения берём из `ts` потока
     * (epoch мс EvoCar `t=`), а не «сейчас». Остановленный/устаревший поток
     * обязан давать «нет данных климата», иначе шаг ±0,5 строится от старой уставки.
     */
    fun stateOf(vehicle: com.evolute.evodeck.core.VehicleGateway.State): ClimateState =
        ClimateSignals.fromRaw(vehicle.raw, if (vehicle.raw.isEmpty()) 0L else vehicle.ts)

    /** Циклический режим обдува для UI (без WINDOW: он отдельной кнопкой). */
    val airflowCycle: List<Airflow> get() = Airflow.CYCLE

    /** Есть ли у действия климат-команда на этой машине. */
    fun hasCommand(action: WheelAction): Boolean = control(action)?.adapterKey != null
}
