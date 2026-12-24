package com.evolute.evodeck.core.trip

import com.evolute.evodeck.core.RangeSignals

/**
 * Чтение CSV поездки. Колонки ищутся **по имени из заголовка**, а не по номеру:
 * старый файл (v1) имеет другие позиции, и позиционный разбор добавлял `range_ev`
 * к генератору (docs/TRIP-STATS.md, B2).
 */
object TripCsv {

    /** Имена колонок v2; `raw` — последняя. */
    const val HEADER =
        "wall_time,uptime_ts,speed,power,soc,voltage,current,hv_voltage,battery_current," +
            "motor_current,engine_rpm,engine_load,batt_kw,engine_state,gear,gear_selector,reverse," +
            "brake,fuel,range_total,range_ev,range_fuel,rpm,coolant,climate,battery_temp,raw"

    fun header(line: String): Map<String, Int> {
        val names = split(line)
        return names.withIndex().associate { it.value.trim().lowercase() to it.index }
    }

    /** [limit] — сколько колонок нужно: `raw` в конце занимает почти всю строку. */
    fun split(line: String, limit: Int = Int.MAX_VALUE): List<String> {
        val out = ArrayList<String>(28)
        val sb = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (quoted && i + 1 < line.length && line[i + 1] == '"') {
                        sb.append('"'); i++
                    } else {
                        quoted = !quoted
                    }
                }
                ch == ',' && !quoted -> {
                    out += sb.toString(); sb.clear()
                    if (out.size >= limit) return out
                }
                else -> sb.append(ch)
            }
            i++
        }
        out += sb.toString()
        return out
    }

    fun sample(f: List<String>, h: Map<String, Int>): TripSample? {
        fun s(name: String): String? = h[name]?.let { f.getOrNull(it) }
        fun d(name: String): Double? = s(name)?.trim()?.toDoubleOrNull()
        fun i(name: String): Int? = s(name)?.trim()?.toDoubleOrNull()?.toInt()
        val ts = d("uptime_ts")?.toLong() ?: return null
        if (ts <= 0L) return null
        val raw = s("raw").orEmpty()
        val rpm = d("engine_rpm") ?: rawValue(raw, "0x2140016c")
        val hv = d("hv_voltage") ?: rawValue(raw, "0x21600100")
        return TripSample(
            tsMs = ts,
            speedKmh = d("speed"),
            battRaw = d("power"),
            hvVolt = hv,
            chargeA = d("motor_current"),
            rpm = rpm,
            // До 1.118 в колонке `fuel` была температура стекла.
            fuelPct = if (rawValue(raw, RangeSignals.NOT_FUEL_ID) != null && rawValue(raw, RangeSignals.FUEL_ID) == null) null
            else d("fuel"),
            rangeFuelKm = i("range_fuel"),
            soc = d("soc")
        )
    }

    /** Пересчёт старого/нового CSV в статистику. */
    fun replay(lines: Sequence<String>, cfg: TripAccumulator.TripConfig = TripAccumulator.TripConfig(PowerUnit.AMP, sourceRateHz = 1)): TripStats {
        val acc = TripAccumulator(cfg)
        var h: Map<String, Int>? = null
        for (line in lines) {
            if (line.isBlank()) continue
            if (h == null) {
                h = header(line)
                continue
            }
            val f = split(line)
            sample(f, h)?.let(acc::feed)
        }
        return acc.stats()
    }

    /** `raw` — `0xID=value,...`; значение по id. */
    fun rawValue(raw: String, id: String): Double? {
        if (raw.isEmpty()) return null
        for (part in raw.split(',')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            if (part.substring(0, i).trim().equals(id, ignoreCase = true)) {
                return part.substring(i + 1).trim().toDoubleOrNull()
            }
        }
        return null
    }
}
