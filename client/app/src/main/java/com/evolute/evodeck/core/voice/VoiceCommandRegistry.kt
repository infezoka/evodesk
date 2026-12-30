package com.evolute.evodeck.core.voice

import android.content.Context
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.GearMapper
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.scenario.ScenarioFeatures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class VoiceRisk { SAFE, CONFIRM }

data class VoiceCommand(
    val id: String,
    val title: String,
    val risk: VoiceRisk,
    /** SeresPlatformAdapter keys and values, applied in one EvoAdapter process. */
    val writes: List<Pair<String, String>>
)

data class VoiceExecResult(val ok: Boolean, val state: String, val message: String)

/**
 * Local allow-list. The relay may only ask for these IDs; anything else is
 * rejected here even if the server is compromised.
 */
object VoiceCommandRegistry {

    private val windows = listOf(
        "ID_VCH_WIN_POSITION_FL",
        "ID_VCH_WIN_POSITION_FR",
        "ID_VCH_WIN_POSITION_RL",
        "ID_VCH_WIN_POSITION_RR"
    )

    val all: List<VoiceCommand> = listOf(
        VoiceCommand(
            "car.windows.close_all",
            "Закрыть все окна",
            VoiceRisk.SAFE,
            windows.map { it to "0" }
        ),
        VoiceCommand(
            "car.windows.open_all",
            "Открыть все окна",
            VoiceRisk.CONFIRM,
            windows.map { it to "100" }
        ),
        VoiceCommand(
            "car.sunroof.close",
            "Закрыть люк",
            VoiceRisk.SAFE,
            listOf("ID_VCH_ROOF_POSITION" to "0")
        ),
        VoiceCommand(
            "car.sunroof.open",
            "Открыть люк",
            VoiceRisk.CONFIRM,
            listOf("ID_VCH_ROOF_POSITION" to "100")
        ),
        VoiceCommand(
            "car.sunshade.close",
            "Закрыть шторку",
            VoiceRisk.SAFE,
            // штатный адаптер: 1 — открыть, 2 — закрыть, 3 — стоп ("0" не двигал шторку).
            listOf(ScenarioFeatures.SUNSHADE_OPEN_KEY to ScenarioFeatures.SUNSHADE_CMD_CLOSE)
        ),
        VoiceCommand(
            "car.sunshade.open",
            "Открыть шторку",
            VoiceRisk.CONFIRM,
            listOf(ScenarioFeatures.SUNSHADE_OPEN_KEY to ScenarioFeatures.SUNSHADE_CMD_OPEN)
        )
    )

    fun byId(id: String): VoiceCommand? = all.firstOrNull { it.id == id }

    /** Почему команду сейчас выполнить нельзя; null — можно. [execute] проверяет это сам, отдельно спрашивает голос EvoDeck до «Точно открыть?». */
    fun refusal(ctx: Context, cmd: VoiceCommand): VoiceExecResult? {
        // Команда приходит с сервера или голосом: на непроверенной прошивке окна, люк и шторку не двигаем.
        com.evolute.evodeck.core.compat.WriteGate.refusal()?.let { return VoiceExecResult(false, "write_closed", it) }
        if (cmd.risk != VoiceRisk.CONFIRM) return null
        if (!VoiceConfig.load(ctx).allowOpen) return VoiceExecResult(false, "remote_open_disabled", "удалённое открытие выключено в EvoDeck")
        if (!isParked()) return VoiceExecResult(false, "not_parked", "открытие разрешено только на паркинге (P, скорость 0)")
        return null
    }

    suspend fun execute(ctx: Context, id: String): VoiceExecResult = withContext(Dispatchers.IO) {
        val cmd = byId(id)
            ?: return@withContext VoiceExecResult(false, "unknown_command", "команда не разрешена: $id")
        refusal(ctx, cmd)?.let { return@withContext it }
        if (cmd.writes.isEmpty()) {
            return@withContext VoiceExecResult(false, "empty", "у команды нет действий")
        }
        val args = cmd.writes.flatMap { listOf(it.first + "=" + it.second) }.toTypedArray()
        Journal.line("VoiceBridge: ${cmd.id} (${cmd.title})")
        val out = try {
            val adbShell = AdbShell(ctx.applicationContext)
            try {
                adbShell.apply("evo-adapter.sh", "setmany", *args)
            } finally {
                runCatching { adbShell.close() }
            }
        } catch (t: Throwable) {
            Journal.err("VoiceBridge ${cmd.id}", t)
            return@withContext VoiceExecResult(false, "transport", t.message ?: "ошибка ADB")
        }
        val line = out.lineSequence().lastOrNull { it.contains("EVOADAPTER_SETMANY") }
            ?: out.trim().lineSequence().lastOrNull().orEmpty()
        if (!line.contains("EVOADAPTER_SETMANY")) {
            return@withContext VoiceExecResult(false, "adapter", line.take(200).ifBlank { "нет ответа EvoAdapter" })
        }
        val wrote = Regex("""\bwrote=(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val fail = Regex("""\bfail=(\d+)""").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        // Writes accepted by the adapter are the success criterion; readback
        // mismatches are reported as "unverified" so a vendor formatting quirk
        // does not turn a closed window into a hard error.
        val ok = wrote > 0 && !line.contains("ERR:")
        VoiceExecResult(
            ok = ok,
            state = when {
                !ok -> "mismatch"
                fail > 0 -> "unverified"
                else -> "ok"
            },
            message = line.take(300)
        )
    }

    /** Local safety gate for CONFIRM commands. Unknown state = not parked. */
    private fun isParked(): Boolean = parked(VehicleGateway.state.value, System.currentTimeMillis())

    /** Снимок старше [PARKED_FRESH_MS] (поток остановлен/сон) — не «на паркинге». */
    const val PARKED_FRESH_MS = 3_000L

    internal fun parked(state: VehicleGateway.State, now: Long): Boolean {
        if (state.ts <= 0L || now - state.ts > PARKED_FRESH_MS) return false
        val gear = GearMapper.map(state.gearSelector, state.reverse)
        return gear == GearMapper.Gear.P && state.speedKmh == 0
    }
}
