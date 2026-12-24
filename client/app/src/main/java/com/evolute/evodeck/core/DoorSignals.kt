package com.evolute.evodeck.core

import android.content.Context

/**
 * Двери, багажник, капот и замок. Подробности и протокол проверки: docs/DOOR-SIGNALS.md.
 *
 * Значение каждой части: true — открыто (заперто для [locked]), false — закрыто
 * (не заперто), null — неизвестно: сигнал не пришёл, не выбран или пришло значение вне
 * таблицы. Неизвестное никогда не превращается в «закрыто».
 */
data class DoorState(
    val fl: Boolean? = null,
    val fr: Boolean? = null,
    val rl: Boolean? = null,
    val rr: Boolean? = null,
    val trunk: Boolean? = null,
    /** Капот (передний отсек). */
    val frunk: Boolean? = null,
    val locked: Boolean? = null
) {
    val doors: List<Boolean?> get() = listOf(fl, fr, rl, rr)
    val openDoors: Int get() = doors.count { it == true }
    val anyDoorOpen: Boolean get() = openDoors > 0
    val anyOpen: Boolean get() = anyDoorOpen || trunk == true || frunk == true

    /** Есть хотя бы одно известное значение двери, багажника или капота. */
    val hasData: Boolean get() = (doors + trunk + frunk).any { it != null }

    /** Четыре двери и багажник известны и закрыты, капот не открыт. */
    val allClosed: Boolean get() = (doors + trunk).all { it == false } && frunk != true

    companion object {
        val UNKNOWN = DoorState()
    }
}

object DoorSignals {

    enum class Part(val key: String, val title: String) {
        FL("fl", "Передняя левая"),
        FR("fr", "Передняя правая"),
        RL("rl", "Задняя левая"),
        RR("rr", "Задняя правая"),
        TRUNK("trunk", "Багажник"),
        FRUNK("frunk", "Капот"),
        LOCK("lock", "Замок водителя")
    }

    data class Candidate(val id: String, val name: String, val note: String)

    /**
     * Имена — из таблицы `vendor.ts.automotive.vehicle.V1_0.VendorProperty`
     * (SeresPublicAdapter.apk), сверены по 1325 ID дампа машины. Значения 0/1 видели
     * только у задней левой (0→1→0 при посадке 06.12 09:37). Остальное — НЕ ПРОВЕРЕНО
     * по одной двери; при путанице лево/право выбор меняется в «Диагностике сигналов».
     */
    val DOOR_CANDIDATES = listOf(
        Candidate("0x21400443", "BCM_DRIVERDOORSTATUS", "водительская"),
        Candidate("0x21400442", "BCM_PASSENGERDOORSTATUS", "передняя пассажирская"),
        Candidate("0x21400441", "BCM_LEFTREARDOORSTATUS", "задняя левая; 0→1→0 при посадке 06.12"),
        Candidate("0x21400444", "BCM_RIGHTREARDOORSTATUS", "задняя правая")
    )
    val TRUNK_CANDIDATES = listOf(Candidate("0x21400445", "BCM_TAILGATESTATUS", "дверь багажника"))
    val FRUNK_CANDIDATES = listOf(Candidate("0x2140044b", "BCM_HOODSTATUS", "капот"))
    val LOCK_CANDIDATES = listOf(
        Candidate("0x2140045a", "BCM_DRIVERDOORLOCKSTATUS", "2 при постановке на охрану, 1 после посадки")
    )

    /**
     * Сводные предупреждения приборки — только для сверки в диагностике, в модель не входят:
     * по ним нельзя понять, какая именно дверь открыта.
     */
    val WARN_CANDIDATES = listOf(
        Candidate("0x21402868", "WARN_A2_CARDOORNOTCLOSED_ID", "«дверь не закрыта»"),
        Candidate("0x214028ba", "WARN_A19_CARDOORNOTCLOSED_FRONT_ID", "передние"),
        Candidate("0x214028bb", "WARN_A21_CARDOORNOTCLOSED_REAR_ID", "задние"),
        Candidate("0x2140042f", "PEPS_KEYNOTINVEHICLEWARNING", "ключ не в машине; 0→1→0 при посадке")
    )

    /** Подтверждено ли по протоколу docs/DOOR-SIGNALS.md (по одной двери). */
    const val VERIFIED = false

    /** Особый «ID»: часть не читается вовсе (значение всегда null). */
    const val OFF = ""

    fun candidates(part: Part): List<Candidate> = when (part) {
        Part.FL, Part.FR, Part.RL, Part.RR -> DOOR_CANDIDATES
        Part.TRUNK -> TRUNK_CANDIDATES
        Part.FRUNK -> FRUNK_CANDIDATES
        Part.LOCK -> LOCK_CANDIDATES
    }

    fun byId(id: String): Candidate? =
        (DOOR_CANDIDATES + TRUNK_CANDIDATES + FRUNK_CANDIDATES + LOCK_CANDIDATES + WARN_CANDIDATES)
            .firstOrNull { it.id == id }

    /** Все ID — в watch-списке, чтобы смена выбора не требовала перезапуска EvoCar. */
    val ALL_IDS: List<String> =
        (DOOR_CANDIDATES + TRUNK_CANDIDATES + FRUNK_CANDIDATES + LOCK_CANDIDATES + WARN_CANDIDATES)
            .map { it.id }.distinct()

    /** Выбор ID по частям; [OFF] — часть не читается. */
    data class DoorMap(
        val fl: String = "0x21400443",
        val fr: String = "0x21400442",
        val rl: String = "0x21400441",
        val rr: String = "0x21400444",
        val trunk: String = "0x21400445",
        val frunk: String = "0x2140044b",
        val lock: String = "0x2140045a"
    ) {
        fun get(part: Part): String = when (part) {
            Part.FL -> fl
            Part.FR -> fr
            Part.RL -> rl
            Part.RR -> rr
            Part.TRUNK -> trunk
            Part.FRUNK -> frunk
            Part.LOCK -> lock
        }

        fun with(part: Part, id: String): DoorMap = when (part) {
            Part.FL -> copy(fl = id)
            Part.FR -> copy(fr = id)
            Part.RL -> copy(rl = id)
            Part.RR -> copy(rr = id)
            Part.TRUNK -> copy(trunk = id)
            Part.FRUNK -> copy(frunk = id)
            Part.LOCK -> copy(lock = id)
        }
    }

    val DEFAULT_MAP = DoorMap()

    /** Только ID из кандидатов отдельной части или [OFF]; иначе — значение по умолчанию. */
    fun sanitize(part: Part, id: String?): String {
        val v = id?.trim()?.lowercase() ?: return DEFAULT_MAP.get(part)
        if (v == OFF) return OFF
        return v.takeIf { c -> candidates(part).any { it.id == c } } ?: DEFAULT_MAP.get(part)
    }

    fun sanitize(m: DoorMap): DoorMap =
        Part.values().fold(DEFAULT_MAP) { acc, p -> acc.with(p, sanitize(p, m.get(p))) }

    /** Дверь/багажник/капот: 0 — закрыто, 1 — открыто; остальное (65535, 2, NaN) — неизвестно. */
    fun open(v: Double?): Boolean? = when (v) {
        0.0 -> false
        1.0 -> true
        else -> null
    }

    /**
     * Замок водителя: 2 — заперто, 1 — не заперто (кандидат: 2 у машины на охране с
     * удалённым прогревом, 1 после посадки); 0 и прочее — неизвестно.
     */
    fun locked(v: Double?): Boolean? = when (v) {
        2.0 -> true
        1.0 -> false
        else -> null
    }

    /** Состояние по сырым значениям и выбранным ID. Чистая функция. */
    fun read(raw: Map<String, Double>, map: DoorMap = DEFAULT_MAP): DoorState {
        fun v(id: String): Double? = if (id == OFF) null else raw[id]
        return DoorState(
            fl = open(v(map.fl)),
            fr = open(v(map.fr)),
            rl = open(v(map.rl)),
            rr = open(v(map.rr)),
            trunk = open(v(map.trunk)),
            frunk = open(v(map.frunk)),
            locked = locked(v(map.lock))
        )
    }

    /** Ключи `doors` в vehicle.json. Неизвестная часть не пишется вовсе. */
    fun toKeys(s: DoorState): Map<String, Int> = buildMap {
        s.fl?.let { put("fl", if (it) 1 else 0) }
        s.fr?.let { put("fr", if (it) 1 else 0) }
        s.rl?.let { put("rl", if (it) 1 else 0) }
        s.rr?.let { put("rr", if (it) 1 else 0) }
        s.trunk?.let { put("trunk", if (it) 1 else 0) }
        s.frunk?.let { put("frunk", if (it) 1 else 0) }
        s.locked?.let { put("locked", if (it) 1 else 0) }
    }

    /** Обратное к [toKeys]: отсутствующий ключ — null. */
    fun fromKeys(k: Map<String, Int>): DoorState {
        fun b(key: String): Boolean? = k[key]?.let { it != 0 }
        return DoorState(b("fl"), b("fr"), b("rl"), b("rr"), b("trunk"), b("frunk"), b("locked"))
    }

    fun encode(m: DoorMap): String = Part.values().joinToString(";") { "${it.key}=${m.get(it)}" }

    fun decode(raw: String?): DoorMap {
        val kv = raw.orEmpty().split(';').mapNotNull { part ->
            val i = part.indexOf('=')
            if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
        }.toMap()
        return Part.values().fold(DEFAULT_MAP) { acc, p ->
            acc.with(p, if (kv.containsKey(p.key)) sanitize(p, kv[p.key]) else DEFAULT_MAP.get(p))
        }
    }
}

/**
 * Управление дверями/багажником. Актуатор НЕ найден и НЕ подтверждён: кнопок и жестов нет,
 * в CarProperty ничего не пишется. Кандидаты из таблицы VendorProperty (только запись,
 * access=2) перечислены в docs/DOOR-SIGNALS.md, раздел 5, вместе с протоколом проверки.
 */
object DoorControl {
    const val AVAILABLE = false
    const val STATUS = "Управление недоступно: актуатор не найден и не подтверждён"
}

/** Выбор ID дверей. SharedPreferences `evodeck_signals`, как у [SignalMapStore]. */
class DoorMapStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(SignalMapStore.PREFS, Context.MODE_PRIVATE)

    fun get(): DoorSignals.DoorMap = DoorSignals.decode(prefs.getString(KEY, null))

    fun set(map: DoorSignals.DoorMap) {
        prefs.edit().putString(KEY, DoorSignals.encode(DoorSignals.sanitize(map))).apply()
    }

    companion object {
        private const val KEY = "door_map"
    }
}
