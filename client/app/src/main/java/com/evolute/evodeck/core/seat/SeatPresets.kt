package com.evolute.evodeck.core.seat

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.StringReader
import java.io.StringWriter
import java.util.Properties

/**
 * Пресет подогрева/вентиляции сиденья: имя и два уровня 0…3.
 *
 * Уровни пишутся в вендорские команды (только запись); фактический уровень карточка
 * берёт из статусов ([SeatStatusSync]). Пресет хранит то, что человек выбрал.
 */
data class SeatPreset(
    val name: String,
    val heat: Int,
    val vent: Int
) {
    /** Имя без лишних пробелов, уровни в пределах 0…3. */
    fun validated(): SeatPreset = copy(
        name = SeatPresets.normalizeName(name),
        heat = heat.coerceIn(0, SeatPresets.MAX_LEVEL),
        vent = vent.coerceIn(0, SeatPresets.MAX_LEVEL)
    )

    /** Совпадает с показанными уровнями (для подсветки чипа на карточке). */
    fun matches(heatLevel: Int, ventLevel: Int): Boolean =
        heat == heatLevel && vent == ventLevel
}

/**
 * Пресеты сидений: встроенные (всегда доступны) и (SharedPreferences).
 *
 * Формат хранения — `java.util.Properties` в одной строке: ключи `p1…p8`,
 * значения `heat,vent,имя`. Properties сам экранирует `=`, `:`, переводы строк и
 * юникод, поэтому имя пользователя не ломает разбор. Без `org.json` — так кодек
 * остаётся чистой JVM-логикой и проверяется unit-тестами.
 */
object SeatPresets {
    /** Уровней 0…3: 0 — выключено. */
    const val MAX_LEVEL = 3

    /** Больше восьми пользовательских пресетов карточка не показывает без прокрутки «на ощупь». */
    const val MAX = 8

    /** Длина имени: длинное имя не влезает в чип даже с прокруткой. */
    const val NAME_MAX = 20

    /** Встроенные пресеты: не хранятся и не удаляются. */
    val builtIn: List<SeatPreset> = listOf(
        SeatPreset("Тепло 2", 2, 0),
        SeatPreset("Вентиляция 2", 0, 2),
        SeatPreset("Выкл", 0, 0)
    )

    private val builtInNames: Set<String> = builtIn.map { it.name.lowercase() }.toSet()

    /** Имя для хранения и показа: без краевых/двойных пробелов, не длиннее [NAME_MAX]. */
    fun normalizeName(raw: String): String = raw.trim()
        .replace(Regex("\\s+"), " ")
        .take(NAME_MAX)

    /** Имя занято встроенным пресетом (его перекрывать нельзя). */
    fun isBuiltIn(name: String): Boolean =
        normalizeName(name).lowercase() in builtInNames

    /**
     * Добавить или обновить пресет. null — имя пустое, занято встроенным
     * или превышен лимит [MAX] (при обновлении существующего лимит не мешает).
     */
    fun add(list: List<SeatPreset>, preset: SeatPreset): List<SeatPreset>? {
        val p = preset.validated()
        if (p.name.isEmpty() || isBuiltIn(p.name)) return null
        val index = list.indexOfFirst { it.name.equals(p.name, ignoreCase = true) }
        if (index >= 0) {
            return list.toMutableList().also { it[index] = p }
        }
        if (list.size >= MAX) return null
        return list + p
    }

    /** Удалить пресет по имени; встроенные не трогаются. */
    fun remove(list: List<SeatPreset>, name: String): List<SeatPreset> {
        val n = normalizeName(name)
        if (n.isEmpty() || isBuiltIn(n)) return list
        return list.filterNot { it.name.equals(n, ignoreCase = true) }
    }

    fun encode(list: List<SeatPreset>): String {
        val props = Properties()
        list.take(MAX).forEachIndexed { index, preset ->
            val p = preset.validated()
            if (p.name.isEmpty()) return@forEachIndexed
            props.setProperty("p${index + 1}", "${p.heat},${p.vent},${p.name}")
        }
        val out = StringWriter()
        props.store(out, null)
        return out.toString()
    }

    fun decode(raw: String?): List<SeatPreset> {
        if (raw.isNullOrBlank()) return emptyList()
        val props = Properties()
        runCatching { props.load(StringReader(raw)) }.getOrElse { return emptyList() }
        return (1..MAX).mapNotNull { index ->
            val value = props.getProperty("p$index") ?: return@mapNotNull null
            // Ровно три части: имя может содержать запятые, но не уровни.
            val parts = value.split(',', limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val heat = parts[0].trim().toIntOrNull() ?: return@mapNotNull null
            val vent = parts[1].trim().toIntOrNull() ?: return@mapNotNull null
            val name = normalizeName(parts[2])
            if (name.isEmpty()) return@mapNotNull null
            SeatPreset(name, heat, vent).validated()
        }.distinctBy { it.name.lowercase() }
    }
}

/**
 * Уровень канала сиденья на карточке. Команды только на запись, фактический
 * уровень приходит статусом ([SeatStatusSync]); пока статус не пришёл (поток не
 * поднят), уровень неизвестен ([known] = false), и тогда любая запись — включая
 * 0 — должна уходить, иначе греющее сиденье нельзя выключить с карточки.
 */
object SeatLevels {
    /** Отправлять ли запись [next] при показанном [current]. */
    fun shouldSend(next: Int, current: Int, known: Boolean): Boolean =
        !known || next != current

    /** «−» доступна при ненулевом уровне или при неизвестном (шлёт 0). */
    fun minusEnabled(level: Int, known: Boolean): Boolean = !known || level > 0

    /** Что «−» отправит: при неизвестном уровне — 0 (выключить наверняка). */
    fun minusTarget(level: Int, known: Boolean): Int =
        if (!known) 0 else (level - 1).coerceAtLeast(0)

    /** Подпись уровня: «?» — не записывали в этой сессии. */
    fun label(level: Int, known: Boolean): String = if (known) "$level" else "?"

    /**
     * Куда ставит тап по палочке [tapped] (1…3): повторный тап по верхней
     * активной палочке выключает канал (0). При неизвестном уровне любой тап
     * задаёт выбранный уровень — первая запись всегда уходит в машину.
     */
    fun barTarget(current: Int, known: Boolean, tapped: Int): Int {
        val t = tapped.coerceIn(1, SeatPresets.MAX_LEVEL)
        val cur = current.coerceIn(0, SeatPresets.MAX_LEVEL)
        return if (known && cur == t) 0 else t
    }

    /**
     * Что записать в каналы: null — не трогать. Порядок отправки — сначала гасим
     * встречный канал, потом ставим выбранный.
     */
    data class Plan(val heat: Int?, val vent: Int?) {
        val isEmpty: Boolean get() = heat == null && vent == null
    }

    /**
     * Подогрев и вентиляция взаимоисключающие (как в штатной панели): ненулевой
     * подогрев гасит вентиляцию (0), ненулевая вентиляция — подогрев. Встречный 0
     * шлём, если канал не нулевой или его уровень неизвестен.
     */
    fun heatPlan(next: Int, heat: Int, heatKnown: Boolean, vent: Int, ventKnown: Boolean): Plan {
        val v = next.coerceIn(0, SeatPresets.MAX_LEVEL)
        val sendHeat = shouldSend(v, heat, heatKnown)
        val ventOff = v > 0 && shouldSend(0, vent, ventKnown)
        return Plan(if (sendHeat) v else null, if (ventOff) 0 else null)
    }

    fun ventPlan(next: Int, heat: Int, heatKnown: Boolean, vent: Int, ventKnown: Boolean): Plan {
        val v = next.coerceIn(0, SeatPresets.MAX_LEVEL)
        val sendVent = shouldSend(v, vent, ventKnown)
        val heatOff = v > 0 && shouldSend(0, heat, heatKnown)
        return Plan(if (heatOff) 0 else null, if (sendVent) v else null)
    }

    /**
     * Уровни пресета без одновременных подогрева и вентиляции: если в старом/     * пресете оба ненулевые, побеждает подогрев. Возвращает (heat, vent).
     */
    fun exclusive(heat: Int, vent: Int): Pair<Int, Int> {
        val h = heat.coerceIn(0, SeatPresets.MAX_LEVEL)
        val v = vent.coerceIn(0, SeatPresets.MAX_LEVEL)
        return if (h > 0) h to 0 else 0 to v
    }

    /** Чип пресета подсвечен, если показанные уровни совпадают с тем, что пресет **ставит**. */
    fun presetActive(preset: SeatPreset, heat: Int, vent: Int): Boolean {
        val (h, v) = exclusive(preset.heat, preset.vent)
        return h == heat && v == vent
    }
}

/** Хранилище пользовательских пресетов в SharedPreferences (`evodeck_seat`). */
class SeatPresetsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(): List<SeatPreset> = SeatPresets.decode(prefs.getString(KEY, null))

    fun set(list: List<SeatPreset>) {
        prefs.edit().putString(KEY, SeatPresets.encode(list)).apply()
    }

    companion object {
        const val PREFS = "evodeck_seat"
        const val KEY = "seat_presets"
    }
}

/**
 * Общий runtime пресетов: карточки водителя/пассажира пишут и читают один список,
 * диалог «Пресеты» меняет его сразу у всех карточек.
 */
object SeatPresetsRuntime {
    private val _presets = MutableStateFlow<List<SeatPreset>>(emptyList())
    val presets: StateFlow<List<SeatPreset>> = _presets

    private var store: SeatPresetsStore? = null

    fun configure(context: Context) {
        val s = SeatPresetsStore(context)
        store = s
        _presets.value = s.get()
    }

    /** true — пресет добавлен/обновлён; false — имя пустое/занято/лимит. */
    fun add(preset: SeatPreset): Boolean {
        val next = SeatPresets.add(_presets.value, preset) ?: return false
        store?.set(next)
        _presets.value = next
        return true
    }

    fun remove(name: String) {
        val next = SeatPresets.remove(_presets.value, name)
        store?.set(next)
        _presets.value = next
    }

    /** Встроенные + , в порядке показа на карточке. */
    fun all(): List<SeatPreset> = SeatPresets.builtIn + _presets.value
}

/**
 * Состояние каналов одной зоны сиденья: оптимистичный уровень записей EvoDeck,
 * сверяемый со статусом машины ([SeatStatusSync]). [heatKnown]/[ventKnown] = true —
 * уровень подтверждён статусом или удачной записью EvoDeck; после перезапуска
 * процесса false, пока не придёт первый снимок потока (палочки не горят).
 */
data class SeatChannelState(
    val heat: Int = 0,
    val vent: Int = 0,
    val heatKnown: Boolean = false,
    val ventKnown: Boolean = false
)

/**
 * Общее состояние всех карточек сидений: одна зона синхронно показывается и в
 * общей карточке на 4 сиденья, и в отдельной карточке этой зоны.
 */
object SeatLevelsRuntime {
    private val _states = MutableStateFlow<Map<String, SeatChannelState>>(emptyMap())
    val states: StateFlow<Map<String, SeatChannelState>> = _states

    fun state(key: String): SeatChannelState = _states.value[key] ?: SeatChannelState()

    /** Атомарно: пишут из главного потока и из очереди [SeatCommands] (фоновый поток). */
    fun set(key: String, value: SeatChannelState) {
        _states.update { it + (key to value) }
    }

    fun update(key: String, transform: (SeatChannelState) -> SeatChannelState) {
        _states.update { it + (key to transform(it[key] ?: SeatChannelState())) }
    }

    /** Сброс для тестов/повторного старта процесса. */
    fun reset() {
        _states.value = emptyMap()
    }
}
