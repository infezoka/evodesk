package com.evolute.evodeck.core.voice.own

import android.content.Context
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateCommand
import com.evolute.evodeck.core.climate.ClimateCommands
import com.evolute.evodeck.core.climate.ClimateControl
import com.evolute.evodeck.core.climate.ClimateMath
import com.evolute.evodeck.core.climate.ClimateResult
import com.evolute.evodeck.core.climate.ClimateRuntime
import com.evolute.evodeck.core.climate.ClimateSetpoint
import com.evolute.evodeck.core.climate.ClimateState
import com.evolute.evodeck.core.climate.ClimateTuning
import com.evolute.evodeck.core.seat.SeatChannel
import com.evolute.evodeck.core.seat.SeatCommand
import com.evolute.evodeck.core.seat.SeatCommands
import com.evolute.evodeck.core.seat.SeatZone
import com.evolute.evodeck.core.steering.SteeringHeatCommands
import com.evolute.evodeck.core.steering.SteeringHeatRuntime
import com.evolute.evodeck.core.voice.VoiceCommandRegistry
import com.evolute.evodeck.core.voice.VoiceExecResult
import com.evolute.evodeck.core.voice.VoiceRisk
import com.evolute.evodeck.core.wheel.WheelClimate
import kotlinx.coroutines.runBlocking

/**
 * Команды машины. Сам в машину не пишет ничего: окна, люк и шторка — `VoiceCommandRegistry`, климат — `ClimateController`, сиденья и руль —
 * их общие очереди. Все запреты (прошивка, разрешение, P и скорость 0, подтверждение владельца) стоят там и действуют и для голоса.
 */
class VoiceCar(private val app: Context) {

    companion object {
        /** Ступень, которую включает «включи подогрев»: 1…3. */
        const val SEAT_LEVEL = 2

        fun question(a: VoiceAction): String? {
            val cmd = (a as? VoiceAction.Car)?.let { VoiceCommandRegistry.byId(it.id) } ?: return null
            if (cmd.risk != VoiceRisk.CONFIRM) return null
            return "Точно ${cmd.title.replaceFirstChar { it.lowercase() }}?"
        }

        /** Отказ [VoiceCommandRegistry] — словами и с тем, что можно сделать. */
        fun refusal(r: VoiceExecResult): Outcome = when (r.state) {
            "write_closed" -> Outcome(false, "Команда закрыта на этой прошивке. Окна, люк и шторку — штатными кнопками", "закрыто на этой прошивке: ${r.message.take(120)}")
            "remote_open_disabled" -> Outcome(false, "Открывать голосом не разрешено. Включить: «Звук и голос» → «Голос EvoDeck»", "открытие не разрешено в настройках")
            "not_parked" -> Outcome(false, "Открываю только на стоянке: передача P, скорость 0", "не P, скорость не 0 или данные машины устарели")
            else -> Outcome(false, "Не вышло: ${r.message.take(100)}", "${r.state}: ${r.message.take(120)}")
        }

        /** Команда климата по фразе. null — строить не из чего; [Same] — уже так. */
        internal fun climate(a: VoiceAction, s: ClimateState, tuning: ClimateTuning): ClimateCommand? = when (a) {
            is VoiceAction.TempStep -> s.targetTemp?.let { tuning.display(it) }?.let { ClimateMath.snap(it + a.delta) }?.let { tuning.wire(it) }?.let(ClimateCommands::temp)
            // wire() прижимает к пределу: «пятьдесят градусов» включило бы самое жаркое.
            is VoiceAction.Temp -> a.celsius.takeIf(ClimateMath::inRange)?.let { tuning.wire(it) }?.let(ClimateCommands::temp)
            is VoiceAction.Comfort -> when (a.what) {
                VoiceAction.Switch.AC -> ClimateCommands.ac(s, a.on)
                VoiceAction.Switch.REAR_GLASS -> ClimateCommands.rearDefrost(s, a.on)
                VoiceAction.Switch.FRONT_GLASS -> ClimateCommands.defrost(s, a.on)
                else -> null
            }
            else -> null
        }

        internal fun same(a: VoiceAction, s: ClimateState): Boolean = a is VoiceAction.Comfort && when (a.what) {
            VoiceAction.Switch.AC -> s.ac == a.on
            VoiceAction.Switch.REAR_GLASS -> s.rearDefrost == a.on
            VoiceAction.Switch.FRONT_GLASS -> s.defrost == a.on
            else -> false
        }

        private fun control(a: VoiceAction): ClimateControl = when ((a as? VoiceAction.Comfort)?.what) {
            VoiceAction.Switch.AC -> ClimateControl.AC
            VoiceAction.Switch.REAR_GLASS -> ClimateControl.REAR_DEFROST
            VoiceAction.Switch.FRONT_GLASS -> ClimateControl.DEFROST
            else -> ClimateControl.TEMP
        }
    }

    /** До вопроса «Точно открыть?»: если всё равно нельзя, не переспрашиваем. */
    fun blocked(a: VoiceAction): Outcome? {
        val cmd = (a as? VoiceAction.Car)?.let { VoiceCommandRegistry.byId(it.id) } ?: return null
        return VoiceCommandRegistry.refusal(app, cmd)?.let(::refusal)
    }

    fun perform(a: VoiceAction): Outcome = runBlocking {
        when {
            a is VoiceAction.Car -> move(a.id)
            a is VoiceAction.Comfort && (a.what == VoiceAction.Switch.SEAT_HEAT || a.what == VoiceAction.Switch.SEAT_VENT) -> seat(a)
            a is VoiceAction.Comfort && a.what == VoiceAction.Switch.WHEEL_HEAT -> wheel(a.on)
            else -> hvac(a)
        }
    }

    private suspend fun move(id: String): Outcome {
        // Проверки повторяются внутри: между вопросом и «да» машина могла тронуться.
        val r = VoiceCommandRegistry.execute(app, id)
        val title = VoiceCommandRegistry.byId(id)?.title ?: id
        return if (r.ok) Outcome(true, "$title: ${if (r.state == "unverified") "команда ушла" else "готово"}", "$id ${r.state}") else refusal(r)
    }

    private suspend fun seat(a: VoiceAction.Comfort): Outcome {
        val channel = if (a.what == VoiceAction.Switch.SEAT_HEAT) SeatChannel.HEAT else SeatChannel.VENT
        val level = if (a.on) SEAT_LEVEL else 0
        val r = SeatCommands.runner(app).run(SeatCommand.Level(SeatZone.DRIVER, channel, level, a.what.title, force = true))
        return if (r.ok) Outcome(true, "${a.what.title}: ${if (a.on) "ступень $level" else "выключено"}") else Outcome(false, r.message ?: "${a.what.title}: не вышло")
    }

    /** У руля команда — «тап по ступени», повторный тап выключает: без известного уровня можно сделать обратное. */
    private suspend fun wheel(on: Boolean): Outcome {
        val title = VoiceAction.Switch.WHEEL_HEAT.title
        SteeringHeatRuntime.onVehicle(VehicleGateway.state.value)
        val now = SteeringHeatRuntime.state.value
        if (!now.known) return Outcome(false, "$title: не вижу, включён ли он сейчас")
        if (on == now.level > 0) return Outcome(true, "$title: уже ${if (on) "включён" else "выключен"}")
        val error = SteeringHeatCommands.apply(app, if (on) SEAT_LEVEL else now.level)
        return if (error == null) Outcome(true, "$title: ${if (on) "ступень $SEAT_LEVEL" else "выключен"}") else Outcome(false, error)
    }

    private suspend fun hvac(a: VoiceAction): Outcome {
        val what = if (a is VoiceAction.Comfort) a.what.title else "температура"
        val c = runCatching { ClimateRuntime.controller(app) }.getOrNull() ?: return Outcome(false, "Климат недоступен")
        if (c.confirmed.isEmpty()) runCatching { ClimateRuntime.refresh(app) }
        runCatching { ClimateRuntime.refreshGate(app) }
        val state = WheelClimate.stateOf(VehicleGateway.state.value)
        val may = c.availability(control(a), state)
        if (!may.enabled) return Outcome(false, "$what: ${may.reason}")
        if (same(a, state)) return Outcome(true, "$what: уже ${if ((a as VoiceAction.Comfort).on) "включён" else "выключен"}")
        val tuning = ClimateSetpoint.load(app)
        val cmd = climate(a, state, tuning) ?: return Outcome(false, "$what: такое значение поставить нельзя")
        return when (val r = c.execute(cmd, state)) {
            is ClimateResult.Sent -> Outcome(
                true, if (a is VoiceAction.Comfort) "$what: ${if (a.on) "включён" else "выключен"}"
                else "Температура: ${ClimateMath.label(tuning.display(cmd.value.toDouble()))}", "${r.cmd.control.id} отправлено"
            )
            is ClimateResult.Unknown -> Outcome(false, "$what: команда ушла, ответа нет", r.reason)
            is ClimateResult.Rejected -> Outcome(false, "$what: ${r.reason}")
            is ClimateResult.Failed -> Outcome(false, "$what: ${r.reason}")
        }
    }
}
