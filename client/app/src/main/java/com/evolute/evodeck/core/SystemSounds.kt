package com.evolute.evodeck.core

/**
 * Какие системные звуки можно регулировать — по ответу прошивки (`EvoAudio list`), а не по списку «как должно
 * быть». Чистая логика: разбор, строки карточки, шаги. Подробно — docs/VOLUME.md.
 */
object SystemSounds {

    /** Группа громкости ICarAudio: одна ручка на все её [usages]. */
    data class Group(val id: Int, val cur: Int, val min: Int, val max: Int, val usages: List<Int>)

    /** Регулятор ICarAudioControl. [type]: 0 — число, 1 — вкл/выкл, 3 — перечисление. */
    data class Control(val id: Int, val cur: Int, val min: Int, val max: Int, val type: Int, val name: String)

    data class Snapshot(val groups: List<Group>, val controls: List<Control>, val errors: List<String> = emptyList())

    enum class Kind { LEVEL, STEPS, SWITCH }

    /**
     * Строка карточки. [reason] != null — регулировать нельзя, это объяснение. [note] — что ещё меняется
     * той же ручкой.
     */
    data class Row(
        val key: String,
        val title: String,
        val kind: Kind,
        val value: Int? = null,
        val min: Int = 0,
        val max: Int = 0,
        val note: String? = null,
        val reason: String? = null
    ) {
        val available: Boolean get() = reason == null && value != null
    }

    private const val USAGE_MEDIA = 1
    private const val USAGE_NOTIFICATION = 5
    /** Экстренные, безопасность, состояние машины: до полной тишины карточка их не опускает. */
    private val SAFETY_USAGES = setOf(1000, 1001, 1002)
    const val SAFETY_FLOOR = 10

    private data class Sound(val key: String, val usage: Int, val title: String)

    private val SOUNDS = listOf(
        Sound("notify", USAGE_NOTIFICATION, "Уведомления"),
        Sound("vehicle", 1002, "Сигналы машины"),
        Sound("safety", 1001, "Сигналы безопасности"),
        Sound("system", 13, "Звуки интерфейса"),
        Sound("alarm", 4, "Будильник"),
        Sound("ring", 6, "Звонок телефона")
    )

    private data class Switch(val key: String, val index: Int, val title: String)

    private const val INDEX_CHIME = 5
    private const val TYPE_BOOL = 1
    private val SWITCHES = listOf(
        Switch("touch", 6, "Звук касаний экрана"),
        Switch("lock", 8, "Сигнал при закрытии замков"),
        Switch("unlock", 7, "Сигнал при открытии замков")
    )

    val KEYS: List<String> = SOUNDS.map { it.key } + "chime" + SWITCHES.map { it.key }

    private val CHIME_LABELS = listOf("Низко", "Средне", "Высоко")

    private fun fields(line: String): Map<String, String> = line.split(' ').mapNotNull {
        val i = it.indexOf('=')
        if (i <= 0) null else it.substring(0, i) to it.substring(i + 1)
    }.toMap()

    /** null — это не ответ `list` (старый evo.dex, ошибка скрипта). Битые строки пропускаются. */
    fun parseList(out: String?): Snapshot? {
        val lines = out.orEmpty().lineSequence().map { it.trim() }.toList()
        if (lines.none { it == "AUDIO_OK list" }) return null
        val groups = ArrayList<Group>()
        val controls = ArrayList<Control>()
        val errors = ArrayList<String>()
        for (l in lines) {
            val f = fields(l)
            fun n(k: String) = f[k]?.toIntOrNull()
            when {
                l.startsWith("GROUP ") -> {
                    val g = Group(
                        n("id") ?: continue, n("cur") ?: continue, n("min") ?: continue, n("max") ?: continue,
                        f["usages"].orEmpty().split(',').mapNotNull { it.toIntOrNull() }
                    )
                    if (g.max > g.min) groups += g
                }
                l.startsWith("CTRL ") -> controls += Control(
                    n("id") ?: continue, n("cur") ?: continue, n("min") ?: continue, n("max") ?: continue,
                    n("type") ?: continue, f["name"].orEmpty()
                )
                l.startsWith("LISTERR ") -> errors += l.removePrefix("LISTERR ")
            }
        }
        return Snapshot(groups, controls, errors)
    }

    fun usageName(usage: Int): String? = when (usage) {
        1 -> "музыка"
        2, 3 -> "разговор"
        4 -> "будильник"
        5, 7, 8, 9, 10 -> "уведомления"
        6 -> "звонок телефона"
        11 -> "озвучка экрана"
        12 -> "навигатор"
        13 -> "звуки интерфейса"
        14 -> "игры"
        16 -> "голосовой ассистент"
        1000 -> "экстренные сигналы"
        1001 -> "сигналы безопасности"
        1002 -> "сигналы машины"
        1003 -> "объявления"
        else -> null
    }

    /**
     * Строки карточки. Звуки одной группы — одна строка: ручка у них общая, и вторая строка врала бы, что её
     * можно крутить отдельно.
     */
    fun rows(s: Snapshot): List<Row> {
        val out = ArrayList<Row>()
        val media = s.groups.firstOrNull { USAGE_MEDIA in it.usages }
        val used = HashSet<Int>()
        for (sound in SOUNDS) {
            val g = s.groups.firstOrNull { sound.usage in it.usages }
            when {
                g == null -> out += Row(sound.key, sound.title, Kind.LEVEL, reason = "в прошивке нет отдельной группы")
                g.id in used -> Unit
                g.id == media?.id -> out += Row(sound.key, sound.title, Kind.LEVEL, reason = "громкость общая с музыкой")
                else -> {
                    used += g.id
                    val own = usageName(sound.usage)
                    val also = g.usages.mapNotNull { usageName(it) }.distinct().filter { it != own }
                    // Номера производителя без известного смысла: молчать о них нельзя — ручка меняет и эти звуки.
                    val unnamed = g.usages.count { usageName(it) == null }
                    val guarded = g.usages.any { it in SAFETY_USAGES }
                    out += Row(
                        sound.key, sound.title, Kind.LEVEL, g.cur,
                        if (guarded) maxOf(g.min, SAFETY_FLOOR.coerceAtMost(g.max)) else g.min, g.max,
                        note = listOfNotNull(
                            also.takeIf { it.isNotEmpty() }?.joinToString(", ", "Вместе с: "),
                            "Меняет и другие звуки прошивки, назначение неизвестно: $unnamed".takeIf { unnamed > 0 }
                        ).joinToString(". ").ifEmpty { null }
                    )
                }
            }
        }
        val chime = s.controls.firstOrNull { it.id == INDEX_CHIME && it.max > it.min }
        out += if (chime == null) Row("chime", "Поворотники и предупреждения", Kind.STEPS, reason = "прошивка не отвечает")
        else Row(
            "chime", "Поворотники и предупреждения", Kind.STEPS, chime.cur, chime.min, chime.max,
            note = "«Низко» — тише, но не выключено"
        )
        for (w in SWITCHES) {
            val c = s.controls.firstOrNull { it.id == w.index }
            out += when {
                c == null -> Row(w.key, w.title, Kind.SWITCH, reason = "в прошивке нет")
                // Под тем же номером — не выключатель: значит, нумерация другая, угадывать нельзя.
                c.type != TYPE_BOOL -> Row(w.key, w.title, Kind.SWITCH, reason = "в прошивке по-другому")
                else -> Row(w.key, w.title, Kind.SWITCH, c.cur, 0, 1)
            }
        }
        // Доступное — сверху; порядок внутри прежний.
        return out.sortedBy { if (it.available) 0 else 1 }
    }

    /** Шаг кнопок −/+: десятая часть шкалы громкости, у предупреждений — одна ступень. */
    fun step(row: Row): Int = if (row.kind == Kind.LEVEL) maxOf(1, (row.max - row.min + 9) / 10) else 1

    /** Новое значение после −/+; null — дальше некуда. Не с сетки — сначала на ближайший шаг в ту сторону. */
    fun next(row: Row, dir: Int): Int? {
        val v = row.value ?: return null
        if (!row.available) return null
        val s = step(row)
        val target = if (dir > 0) (Math.floorDiv(v, s) + 1) * s else (Math.floorDiv(v - 1, s)) * s
        val n = target.coerceIn(row.min, row.max)
        // Ниже нижней границы карточки (поставили в другом месте) «−» не должен делать громче.
        return n.takeIf { if (dir > 0) it > v else it < v }
    }

    /** Можно ли писать [value]: строка доступна, значение в пределах, которые назвала машина. */
    fun accepts(row: Row, value: Int): Boolean = row.available && value in row.min..row.max

    fun label(row: Row): String {
        val v = row.value ?: return "—"
        return when (row.kind) {
            Kind.SWITCH -> if (v != 0) "Вкл" else "Выкл"
            Kind.STEPS -> if (row.min == 0 && row.max == 2) CHIME_LABELS.getOrElse(v) { "$v" } else "$v из ${row.max}"
            Kind.LEVEL -> if (row.max == 100) "$v%" else "$v из ${row.max}"
        }
    }

    /** Итог записи: [value] — что прошивка вернула обратным чтением. */
    data class Written(val value: Int?, val error: String?) {
        val ok: Boolean get() = error == null
    }

    /** Успех — только если обратное чтение совпало с запрошенным. */
    fun written(out: String?, key: String, wanted: Int): Written {
        val line = out.orEmpty().lineSequence().map { it.trim() }.firstOrNull { it.startsWith("AUDIO_OK $key=") }
            ?: return Written(null, failure(out))
        val v = fields(line)[key]?.toIntOrNull() ?: return Written(null, "ответ не разобран")
        return if (v == wanted) Written(v, null) else Written(v, "прошивка оставила $v")
    }

    /** Ответ диагностики `usage N …`/`group ID …`. [usage] — null для `group`. В интерфейсе не используется. */
    data class Probe(val usage: Int?, val group: Int, val cur: Int, val min: Int, val max: Int)

    fun parseProbe(out: String?): Probe? {
        val line = out.orEmpty().lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("AUDIO_OK usage=") || it.startsWith("AUDIO_OK group=") } ?: return null
        val f = fields(line)
        fun n(k: String) = f[k]?.toIntOrNull()
        return Probe(
            if ("usage" in f) n("usage") ?: return null else null,
            n("group") ?: return null, n("cur") ?: return null, n("min") ?: return null, n("max") ?: return null
        )
    }

    /** Понятная причина из `AUDIO_FAIL …`/`APPLY_FAIL …`. */
    fun failure(out: String?): String {
        val t = out.orEmpty()
        return when {
            t.contains("shared with media") -> "громкость общая с музыкой"
            t.contains("AUDIO_FAIL no group ") || t.contains("no group for usage") -> "в прошивке нет отдельной группы"
            t.contains("not a switch") || t.contains("no control") -> "в прошивке нет такой настройки"
            t.contains("out of ") -> "значение вне диапазона"
            t.contains("usage:") -> "в сборке старый evo.dex — его нужно пересобрать"
            t.contains("DeadObject") || t.contains("no car_service") || t.contains("no audio") ||
                t.contains("no enhanced_audio") -> "аудиосервис машины не отвечает"
            t.isBlank() -> "нет ответа (нужен root ADB)"
            else -> t.lineSequence().last { it.isNotBlank() }.trim().take(120)
        }
    }
}
