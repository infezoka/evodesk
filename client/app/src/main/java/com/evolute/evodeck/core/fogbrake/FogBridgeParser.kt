package com.evolute.evodeck.core.fogbrake

/**
 * Разбор строк `EvoCar serve` для встроенного FogBrake.
 * Эхо `EVOCAR_SET` другого id не должно считаться командой ПТФ от EvoDeck,
 * а `EVOCAR_FAILSAFE_FAIL` — успешным failsafe.
 */
sealed class FogBridgeEvent {
    object Failsafe : FogBridgeEvent()
    object FailsafeFail : FogBridgeEvent()
    data class FogSet(val on: Boolean) : FogBridgeEvent()
    object OtherSet : FogBridgeEvent()
    object Fail : FogBridgeEvent()
    object Other : FogBridgeEvent()
}

object FogBridgeParser {
    private val ID = Regex("""\bid=(0x[0-9a-fA-F]+)""")
    private val VALUE = Regex("""\bvalue=(\S+)""")

    fun parse(line: String, fogId: String = "0x214002e1"): FogBridgeEvent = when {
        line.startsWith("EVOCAR_FAILSAFE_FAIL") -> FogBridgeEvent.FailsafeFail
        line == "EVOCAR_FAILSAFE" || line.startsWith("EVOCAR_FAILSAFE ") -> FogBridgeEvent.Failsafe
        line.startsWith("EVOCAR_SET ") -> {
            val id = ID.find(line)?.groupValues?.get(1)?.lowercase()
            if (id != null && id == fogId.lowercase()) {
                FogBridgeEvent.FogSet(VALUE.find(line)?.groupValues?.get(1) == "1")
            } else {
                FogBridgeEvent.OtherSet
            }
        }
        line == "EVOCAR_FAIL" || line.startsWith("EVOCAR_FAIL ") -> FogBridgeEvent.Fail
        else -> FogBridgeEvent.Other
    }

    /** Считаем лампу включённой EvoDeck после рестарта, только если последняя команда была недавно и часы не откатились. */
    fun ownLampAfterRestart(
        lastOn: Boolean,
        lastAtWallMs: Long,
        nowWallMs: Long,
        windowMs: Long = 60_000L
    ): Boolean {
        if (!lastOn || lastAtWallMs <= 0L) return false
        val age = nowWallMs - lastAtWallMs
        return age >= 0L && age < windowMs
    }
}
