package com.evolute.evodeck.core.trip

import java.util.Properties

/**
 * Компактный sidecar `.stats` (java.util.Properties): история читает только его,
 * а CSV остаётся сырым логом. `v` обязателен — файл без версии считается чужим.
 */
object TripStatsCodec {

    fun encode(s: TripStats): String {
        val p = Properties()
        fun put(k: String, v: Any?) { p.setProperty(k, v?.toString() ?: "") }
        put("v", s.version)
        put("start", s.startWall)
        put("end", s.endWall)
        put("dur", s.durationMs)
        put("mov", s.movingMs)
        put("gap", s.gapMs)
        put("interp", s.interpMs)
        put("nopwr", s.noPowerMs)
        put("dist", s.distanceKm)
        put("dist_ev", s.distanceEvKm)
        put("dist_ice", s.distanceIceKm)
        put("dist_unk", s.distanceUnknownKm)
        put("out", s.battOutKwh)
        put("in", s.battInKwh)
        put("out_mov", s.battOutMovingKwh)
        put("in_mov", s.battInMovingKwh)
        put("regen", s.regenKwh)
        put("gen", s.generatorKwh)
        put("grid", s.gridKwh)
        put("other", s.otherInKwh)
        put("regen_mov", s.regenMovingKwh)
        put("other_mov", s.otherInMovingKwh)
        put("regen_assumed", s.regenAssumed)
        put("eng", s.engineMs)
        put("eng_mov", s.engineMovingMs)
        put("eng_park", s.engineParkedMs)
        put("starts", s.engineStarts)
        put("eng_known", s.engineKnownMs)
        put("started", s.startedRunning)
        put("soc_s", s.socStart)
        put("soc_e", s.socEnd)
        put("fuel_s", s.fuelStartPct)
        put("fuel_e", s.fuelEndPct)
        put("fuel_used", s.fuelUsedPct)
        put("refuels", s.refuels)
        put("rng_s", s.rangeFuelStartKm)
        put("rng_e", s.rangeFuelEndKm)
        put("unit", s.powerUnit.name)
        put("hz", s.sourceRateHz)
        val out = java.io.StringWriter()
        p.store(out, null)
        return out.toString()
    }

    fun decode(text: String?): TripStats? {
        if (text.isNullOrBlank()) return null
        val p = Properties()
        return runCatching {
            p.load(java.io.StringReader(text))
            val v = p.getProperty("v")?.toIntOrNull() ?: return null
            if (v != TripStats.VERSION) return null
            fun s(k: String): String? = p.getProperty(k)?.takeIf { it.isNotBlank() }
            fun d(k: String): Double = s(k)?.toDoubleOrNull() ?: 0.0
            fun dn(k: String): Double? = s(k)?.toDoubleOrNull()
            fun l(k: String): Long = s(k)?.toDoubleOrNull()?.toLong() ?: 0L
            fun i(k: String): Int = s(k)?.toDoubleOrNull()?.toInt() ?: 0
            fun b(k: String): Boolean = s(k)?.toBooleanStrictOrNull() ?: false
            // OTHER бывает только на стоянке (v < 1), рекуперация — только в движении.
            val regenMov = dn("regen_mov") ?: d("regen")
            val otherMov = dn("other_mov") ?: 0.0
            TripStats(
                regenMovingKwh = regenMov, otherInMovingKwh = otherMov,
                startWall = l("start"), endWall = l("end"),
                durationMs = l("dur"), movingMs = l("mov"), gapMs = l("gap"),
                interpMs = l("interp"), noPowerMs = l("nopwr"),
                distanceKm = d("dist"), distanceEvKm = d("dist_ev"),
                distanceIceKm = d("dist_ice"), distanceUnknownKm = d("dist_unk"),
                battOutKwh = d("out"), battInKwh = d("in"),
                battOutMovingKwh = d("out_mov"), battInMovingKwh = d("in_mov"),
                regenKwh = d("regen"), generatorKwh = d("gen"),
                gridKwh = d("grid"), otherInKwh = d("other"),
                regenAssumed = b("regen_assumed"),
                engineMs = l("eng"), engineMovingMs = l("eng_mov"),
                engineParkedMs = l("eng_park"), engineStarts = i("starts"),
                engineKnownMs = l("eng_known"), startedRunning = b("started"),
                socStart = dn("soc_s"), socEnd = dn("soc_e"),
                fuelStartPct = dn("fuel_s"), fuelEndPct = dn("fuel_e"),
                fuelUsedPct = d("fuel_used"), refuels = i("refuels"),
                rangeFuelStartKm = dn("rng_s")?.toInt(),
                rangeFuelEndKm = dn("rng_e")?.toInt(),
                powerUnit = s("unit")?.let { runCatching { PowerUnit.valueOf(it) }.getOrNull() }
                    ?: PowerUnit.AMP,
                sourceRateHz = i("hz").takeIf { it > 0 } ?: 1
            )
        }.getOrNull()
    }

    fun fileText(s: TripStats): String = encode(s)
}
