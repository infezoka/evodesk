package com.evolute.evodeck.core.climate

import android.content.Context
import java.util.Locale
import kotlin.math.abs

/**
 * Единственное место, где уставка человека связывается с калибровкой датчика:
 * `T_wire = clamp(snap(T_set + biasC + E), 17…32)`, где E — [ClimateCalibration.loop], а не поправка показа.
 * Карточка, пресеты, сценарии и руль берут настройку отсюда и считают через [ClimateTuning.wire]/[ClimateTuning.display].
 *
 * Компенсация решается в момент отправки. Когда режим климата меняется, EvoDeck сам уставку не переписывает.
 */
object ClimateSetpoint {

    fun tuning(
        base: ClimateTuning,
        calibration: ClimateCalibration,
        nowMs: Long = System.currentTimeMillis()
    ): ClimateTuning {
        val loop = calibration.loop(nowMs = nowMs)
        // Компенсацию выключили, а в машине ещё старая уставка — показываем её честно, без пересчёта.
        val sent = calibration.live.takeIf { calibration.loopEnabled }
        return base.copy(
            loopC = loop.compensationC, loopReason = loop.reason,
            sentWireC = sent?.sentWireC, sentLoopC = sent?.sentLoopC ?: 0.0
        )
    }

    /** Из хранилища: сценарии и руль работают и без карточки на экране. */
    fun load(ctx: Context): ClimateTuning = tuning(
        runCatching { ClimateTuningStore(ctx).get() }.getOrDefault(ClimateTuningRuntime.tuning.value),
        ClimateCalibrationRuntime.calibration.value.let { now ->
            runCatching {
                ClimateCalibrationStore(ctx).get().let { it.copy(live = now.live.copy(condition = it.live.condition)) }
            }.getOrDefault(now)
        }
    )

    /** Что уйдёт в HVAC, чтобы в салоне было [userTarget]. */
    fun wireTarget(
        userTarget: Double?,
        calibration: ClimateCalibration,
        base: ClimateTuning = ClimateTuning()
    ): Double? = tuning(base, calibration).wire(userTarget)

    /** Команды «Моего» пресета: уставка со сдвигом; уже выставленную (в пределах допуска) не шлём. */
    fun shifted(cmds: List<ClimateCommand>, state: ClimateState, tuning: ClimateTuning): List<ClimateCommand> =
        cmds.mapNotNull { cmd ->
            if (cmd.control != ClimateControl.TEMP) return@mapNotNull cmd
            val wire = tuning.wire(cmd.value.toDoubleOrNull()) ?: return@mapNotNull null
            val cur = state.targetTemp
            if (cur != null && abs(cur - wire) < tuning.reachedToleranceC) null else ClimateCommands.temp(wire)
        }

    /** Строка журнала: выбор человека, ручное смещение и компенсация — раздельно. */
    fun describe(target: Double, tuning: ClimateTuning): String =
        "уставка ${ClimateMath.label(target)} → ${ClimateMath.label(tuning.wire(target))} (смещение ${tuning.biasLabel}" +
            "); wire=${"%.1f".format(Locale.ROOT, tuning.wire(target) ?: Double.NaN)}" +
            " loop=${"%+.1f".format(Locale.ROOT, tuning.loopC)} (${tuning.loopReason.text})"

    /** Предупреждение, если нужная уставка вне 17…32; null — всё достижимо или сдвига нет. */
    fun limitWarning(target: Double?, tuning: ClimateTuning): String? {
        if (target == null || tuning.shiftC == 0.0 || !tuning.limited(target)) return null
        val wire = tuning.wire(target) ?: return null
        return "Нужно ${"%.1f".format(Locale.ROOT, target + tuning.shiftC)}°, предел климата — " +
            "${"%.0f".format(Locale.ROOT, wire)}° (${ClimateMath.label(wire)}): ${ClimateMath.label(target)}° может не выйти"
    }
}
