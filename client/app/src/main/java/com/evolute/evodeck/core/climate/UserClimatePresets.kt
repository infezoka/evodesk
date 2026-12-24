package com.evolute.evodeck.core.climate

import android.content.Context
import java.util.Locale

/**
 * Пользовательский пресет климата: именованный набор уставок.
 *
 * Поле `null` — «этот параметр не трогать». Пресет не хранит «слепых» значений:
 * `commands()` строит команду только для валидного поля и только если у элемента
 * есть подтверждённый ключ F515. Пустой список — «нечего отправлять», не ошибка.
 */
data class UserClimatePreset(
    val id: String,
    val name: String,
    val temp: Double? = null,
    val fan: Int? = null,
    val airflow: Airflow? = null,
    val ac: Boolean? = null,
    val auto: Boolean? = null,
    val defrost: Boolean? = null
)

/**
 * Хранилище и построение команд пользовательских пресетов.
 *
 * Формат — SharedPreferences строка (без `org.json`, чтобы всё, кроме доступа к
 * контексту, проверялось unit-тестами на JVM): первая строка `v1`, дальше по
 * строке на пресет, поля через табуляцию:
 *
 * ```
 * v1
 * <id>\t<name>\t<temp>\t<fan>\t<airflow>\t<ac>\t<auto>\t<defrost>
 * ```
 *
 * - пустое поле = `null` («не трогать»); `ac/auto/defrost` — `1`/`0`;
 * - `airflow` — имя [Airflow] (`FACE`, `FOOT_WINDOW`, …);
 * - `name` экранируется процентами (`%`, табуляция, перевод строки), чтобы имя
 *   с разделителем не ломало файл;
 * - кривые значения (температура вне 17…32 или не на сетке 0,5; вентилятор вне
 *   1…9; неизвестный обдув) читаются как `null`, а не как «примерно то же»;
 * - дубли id схлопываются (первый выигрывает), список ограничен [MAX] = 20.
 */
object UserClimatePresets {

    const val PREFS = "evodeck_climate_presets"
    const val KEY = "user_presets"
    const val FORMAT = "v1"
    /** Какие пресеты показывать на карточке (id: `builtin:<name>` / `pN`). */
    const val CARD_KEY = "card_presets"

    fun cardVisible(ctx: Context): Set<String> = runCatching {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(CARD_KEY, emptySet())?.toSet() ?: emptySet()
    }.getOrDefault(emptySet())

    fun setCardVisible(ctx: Context, ids: Set<String>) {
        runCatching {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putStringSet(CARD_KEY, ids.toSet()).apply()
        }
    }

    fun builtinCardId(p: ClimatePreset): String = "builtin:${p.name}"

    fun toggleCardVisible(current: Set<String>, id: String): Set<String> =
        if (id in current) current - id else current + id

    /** Больше пресетов не храним: список в «⋯» и так длинный, а лимит — защита от мусора. */
    const val MAX = 20

    /** Пределы имени: короткая подпись на кнопке. */
    const val NAME_MAX = 40

    // ------------------------------------------------------------------ API

    /** Сохранённые пресеты (пустой список — нет ни одного или хранилище недоступно). */
    fun list(ctx: Context): List<UserClimatePreset> = decode(readRaw(ctx))

    /**
     * Сохранить пресет: по совпадающему [UserClimatePreset.id] — заменить, иначе
     * добавить. Пустой id получает новый уникальный. Если список уже полон
     * ([MAX]) и это новый пресет — исключение (UI показывает причину), а не
     * тихая потеря данных.
     */
    fun save(ctx: Context, p: UserClimatePreset): List<UserClimatePreset> {
        val current = list(ctx)
        val known = p.id.trim().let { id -> current.any { it.id == id } }
        val next = merge(current, p)
        if (!known && next.size == current.size && next == current) {
            throw IllegalStateException("лимит ${MAX} пресетов — удалите лишний")
        }
        if (next != current) writeRaw(ctx, encode(next))
        return next
    }

    /**
     * Удалить по id; возвращает оставшиеся пресеты. id убирается и из [CARD_KEY]:
     * иначе новый пресет, получивший тот же `pN`, сам появился бы на карточке.
     */
    fun delete(ctx: Context, id: String): List<UserClimatePreset> {
        val current = list(ctx)
        val next = remove(current, id)
        if (next != current) writeRaw(ctx, encode(next))
        val visible = cardVisible(ctx)
        val cleaned = cardWithout(visible, id)
        if (cleaned != visible) setCardVisible(ctx, cleaned)
        return next
    }

    /** Набор id карточки без удалённого пресета (чистая функция для тестов). */
    fun cardWithout(visible: Set<String>, id: String): Set<String> = visible - id.trim()

    /**
     * Команды пресета по порядку: AUTO → уставка → вентилятор → обдув → A/C →
     * обдув стекла. Команды строятся **от текущего состояния**: A/C и обдув — не
     * «слепые» переключатели, иначе пресет мог сделать обратное выбранному.
     */
    fun commands(p: UserClimatePreset, state: ClimateState): List<ClimateCommand> {
        val v = validated(p)
        val out = ArrayList<ClimateCommand>(8)
        // AUTO — тоже клавиша-тумблер: жмём только если точно известно, что он выключен.
        if (v.auto == true && state.auto == false) ClimateCommands.autoOn(state)?.let(out::add)
        v.temp?.let { ClimateCommands.temp(it)?.let(out::add) }
        v.fan?.let { if (state.fan != it) ClimateCommands.fan(it)?.let(out::add) }
        v.airflow?.let { target ->
            airflowSteps(state.airflow, target).forEach { step ->
                ClimateCommands.airflow(step)?.let(out::add)
            }
        }
        v.ac?.let { ClimateCommands.ac(state, it)?.let(out::add) }
        v.defrost?.let { ClimateCommands.defrost(state, it)?.let(out::add) }
        return out
    }

    /**
     * Команды «обдув» от [from] до [target]. `0x21400362` принимает **код целевого
     * режима** (проверено 2026-12-19), поэтому нужна одна команда с целью, а не серия
     * нажатий; текущий режим нужен только чтобы не слать уже выставленное. Режим без
     * кода ([Airflow.settable] = false) не шлём.
     */
    fun airflowSteps(from: Airflow?, target: Airflow): List<Airflow> = when {
        !target.settable -> emptyList()
        from == target -> emptyList()
        else -> listOf(target)
    }

    /** Все поля в допустимых пределах; имя непустое, id непустой (иначе генерируется). */
    fun validated(p: UserClimatePreset, existing: List<UserClimatePreset> = emptyList()): UserClimatePreset =
        p.copy(
            id = p.id.trim().ifEmpty { newId(existing) },
            name = name(p.name),
            temp = p.temp?.takeIf {
                !it.isNaN() && ClimateMath.inRange(it) && ClimateMath.onGrid(it)
            },
            fan = p.fan?.takeIf { it in ClimateLimits.FAN_MIN..ClimateLimits.FAN_MAX },
            airflow = p.airflow?.takeIf { it.settable },
            ac = p.ac,
            auto = p.auto,
            defrost = p.defrost
        )

    /**
     * Замена по id или добавление с учётом лимита (чистая функция, для тестов).
     * Пустой id получает уникальный `pN`. При заполненном списке и новом id —
     * список не меняется.
     */
    fun merge(list: List<UserClimatePreset>, p: UserClimatePreset): List<UserClimatePreset> {
        val preset = validated(p, list)
        val idx = list.indexOfFirst { it.id == preset.id }
        if (idx >= 0) return list.toMutableList().apply { this[idx] = preset }
        if (list.size >= MAX) return list
        return list + preset
    }

    fun remove(list: List<UserClimatePreset>, id: String): List<UserClimatePreset> =
        list.filterNot { it.id == id.trim() }

    /** Следующий свободный id: `p1`, `p2`, … (уникальность важнее красоты). */
    fun newId(existing: List<UserClimatePreset>): String {
        val taken = existing.map { it.id }.toSet()
        var n = existing.size + 1
        while ("p$n" in taken) n++
        return "p$n"
    }

    // ------------------------------------------------------------ формат

    fun encode(list: List<UserClimatePreset>): String = buildString {
        append(FORMAT).append('\n')
        list.take(MAX).forEach { raw ->
            val p = validated(raw)
            append(p.id).append('\t')
            append(escape(p.name)).append('\t')
            append(p.temp?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "").append('\t')
            append(p.fan?.toString() ?: "").append('\t')
            append(p.airflow?.name ?: "").append('\t')
            append(flag(p.ac)).append('\t')
            append(flag(p.auto)).append('\t')
            append(flag(p.defrost)).append('\n')
        }
    }

    fun decode(raw: String?): List<UserClimatePreset> {
        val text = raw?.takeIf { it.isNotBlank() } ?: return emptyList()
        val lines = text.lineSequence().map { it.trimEnd('\r') }.toList()
        if (lines.firstOrNull()?.trim() != FORMAT) return emptyList()
        val out = ArrayList<UserClimatePreset>(MAX)
        val ids = HashSet<String>(MAX)
        for (line in lines.drop(1)) {
            if (line.isBlank()) continue
            val f = line.split('\t')
            if (f.size < 8) continue
            val id = f[0].trim()
            if (id.isEmpty() || !ids.add(id)) continue
            val p = validated(
                UserClimatePreset(
                    id = id,
                    name = unescape(f[1]),
                    temp = f[2].trim().toDoubleOrNull(),
                    fan = f[3].trim().toIntOrNull(),
                    airflow = f[4].trim().takeIf { it.isNotEmpty() }
                        ?.let { name -> Airflow.entries.firstOrNull { it.name == name } },
                    ac = bool(f[5]),
                    auto = bool(f[6]),
                    defrost = bool(f[7])
                )
            )
            out += p
            if (out.size >= MAX) break
        }
        return out
    }

    // ----------------------------------------------------------- служебное

    private fun name(raw: String): String =
        raw.trim().take(NAME_MAX).ifEmpty { "Пресет" }

    private fun flag(v: Boolean?): String = when (v) {
        true -> "1"
        false -> "0"
        null -> ""
    }

    private fun bool(raw: String): Boolean? = when (raw.trim()) {
        "1" -> true
        "0" -> false
        else -> null
    }

    /** Экранирование имени: только служебные символы формата. */
    private fun escape(s: String): String = buildString(s.length) {
        s.forEach { c ->
            when (c) {
                '%', '\t', '\n', '\r' -> append('%').append(c.code.toString(16).padStart(2, '0'))
                else -> append(c)
            }
        }
    }

    private fun unescape(s: String): String {
        if ('%' !in s) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '%' && i + 2 < s.length) {
                val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    out.append(code.toChar())
                    i += 3
                    continue
                }
            }
            out.append(s[i])
            i++
        }
        return out.toString()
    }

    // ------------------------------------------------ показ на карточке

    /** Флаг «показывать полосу пресетов на карточке климата»; по умолчанию выкл. */
    const val KEY_SHOW_ON_CARD = "show_on_card"

    /**
     * Пресеты — «по запросу»: на карточке полоса только если владелец включил её в
     * «Настройках пресетов». В окне «⋯» пресеты доступны всегда.
     */
    fun showOnCard(ctx: Context): Boolean = runCatching {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHOW_ON_CARD, false)
    }.getOrDefault(false)

    fun setShowOnCard(ctx: Context, show: Boolean) {
        runCatching {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SHOW_ON_CARD, show).apply()
        }
    }

    private fun readRaw(ctx: Context): String? = runCatching {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
    }.getOrNull()

    private fun writeRaw(ctx: Context, text: String) {
        runCatching {
            ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, text).apply()
        }
    }
}
