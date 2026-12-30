package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.climate.ClimateLimits
import com.evolute.evodeck.core.climate.ClimateMath
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import kotlin.math.abs

/*
 * Команды по обучению: что запомнено, какие свойства годятся в команды и что предложить человеку (docs/FIRMWARE-COMPAT.md,
 * «Команды по обучению»). Чистая логика без Android и без записи. Белый список — [WriteAllow], право записи — [DynamicWritePolicy].
 *
 * Номер команды берётся только отсюда: чтение о командах не знает, а команды не берут номеров у чтения.
 */

/** Свойство-команда, которое при обучении менялось так, как меняется команда этой функции. */
data class ObservedCommand(val key: String, val name: String)

/** Положение функции: что послать и что после этого должен показать сигнал чтения. */
data class CommandStep(val label: String, val send: Double, val read: Double)

/** Все положения и возврат в исходное. */
data class CommandWalk(val steps: List<CommandStep>, val back: CommandStep) {
    /** Те же значения; подписи не важны. */
    fun same(o: CommandWalk): Boolean = (steps + back).map { it.send to it.read } == (o.steps + o.back).map { it.send to it.read }
}

/** Команда, проверенная записью на этой машине. Поля дублируют проверенное: разошлось с нынешним — команда не действует. */
data class LearnedCommand(
    val key: String,
    val name: String,
    val type: String,
    val access: Int,
    val steps: List<CommandStep>,
    val back: CommandStep,
    /** Сигнал, по которому проверяли. */
    val readKey: String,
    /** `true` — номер уже был верным в коде, проверка его подтвердила. */
    val fromTable: Boolean,
    /** Код этой установки EvoDeck: файл с другой машины права записи не даёт. */
    val device: String,
    /** Когда команда проверена именно записью; 0 — не проверена. */
    val writeVerifiedAtMs: Long,
    val app: String,
    /** Клавиша «меньше» у пары клавиш. */
    val down: String? = null
) {
    val walk: CommandWalk get() = CommandWalk(steps, back)
}

/** Откуда взялся кандидат в команды. Порядок — порядок показа; выбирает человек. */
enum class CommandSource(val label: String) {
    STATIC("номер из кода, таблица прошивки его подтверждает: проверка ничего не изменит"),
    NAME("таблица прошивки: точное имя этой команды, номер другой"),
    SEEN("наблюдение: менялась вместе с функцией при обучении"),
    TABLE("таблица прошивки: похожее имя, при обучении не менялась")
}

/** Всё, что показываем человеку до отправки и по чему сверяем ответ. */
data class CommandPlan(
    val spec: WriteSpec,
    val key: String,
    val name: String,
    val type: String,
    val access: Int,
    val source: CommandSource,
    val readKey: String,
    val readName: String?,
    val walk: CommandWalk,
    val down: String? = null
) {
    /** Значение чтения [got] — это положение [step]. */
    fun matches(got: Double?, step: CommandStep): Boolean = got != null && (abs(got - step.read) <= tolerance ||
        (step.read in spec.sameOff && got in spec.sameOff))

    /** Уставка приходит как float: допуск меньше половины шага сетки. */
    private val tolerance: Double get() = if (spec.kind == WriteKind.SETPOINT) 0.1 else 0.01
}

object WriteRules {

    /** Знает ли прошивка команду без обучения: имя стоит на своём номере. Таблицы нет вовсе — решает код, как раньше. */
    fun tableKnows(spec: WriteSpec, names: Map<String, String>): Boolean {
        if (names.isEmpty()) return true
        val ids = PropTables.ids(names)
        return listOfNotNull(spec.refId, spec.downId).all { ref -> PropTables.aliases(ReferenceNames.ALL.getValue(ref)).any { ids[it] == ref } }
    }

    /** Почему [key] не может быть командой действия [spec]; null — подходит. [own] — привязки этой машины. */
    fun commandRefusal(
        spec: WriteSpec, key: String, access: Int?, names: Map<String, String>, own: Collection<LearnedBinding>
    ): String? = refusal(spec, spec.refId, spec.name, key, access, names, own)

    private fun refusal(
        spec: WriteSpec, ref: String, name: Regex, key: String, access: Int?, names: Map<String, String>, own: Collection<LearnedBinding>
    ): String? {
        val full = names[key]
        val aliases = full?.let(PropTables::aliases).orEmpty()
        return when {
            !PropId.valid(key) || '@' in key -> "номер с зоной или неверный"
            !PropId.sameType(ref, key) -> "другой тип: ${PropId.type(key)}"
            access != 2 -> "это не команда (access=${access ?: "?"})"
            full == null -> "имени в прошивке нет"
            aliases.any { WriteAllow.forbidden(spec, it) } -> "имя $full относится к запрещённым узлам"
            aliases.none { name.containsMatchIn(it) } -> "имя $full не похоже на эту функцию"
            aliases.any { a -> KNOWN[a].let { it != null && it != ref } } -> "по имени это другой известный сигнал"
            // Наш номер под другим именем: годится, только если видно, куда переехал его прежний хозяин.
            key != ref && key in ReferenceNames.NAMES && aliases.none { KNOWN[it] == ref } && lost(key, names) ->
                "этот номер EvoDeck знает как ${ReferenceNames.NAMES[key]}, а где тот теперь — неизвестно"
            own.any { it.readKey.let(PropId::base) == key } -> "по этому номеру читается состояние функции"
            own.any { it.action != spec.action && (it.command?.key == key || it.command?.down == key) } -> "номер уже назначен другой функции"
            else -> null
        }
    }

    private fun lost(ref: String, names: Map<String, String>): Boolean {
        val ids = PropTables.ids(names)
        return PropTables.aliases(ReferenceNames.NAMES.getValue(ref)).none { it in ids }
    }

    private val KNOWN: Map<String, String> by lazy { PropTables.ids(ReferenceNames.NAMES) }

    /** Клавиша «меньше» к клавише [up]: то же имя с `DOWN` вместо `UP`, со всеми теми же проверками. null — нет такой. */
    fun downOf(spec: WriteSpec, up: String, e: DynamicWritePolicy.Env, own: Collection<LearnedBinding>): String? {
        val ref = spec.downId ?: return null
        val ids = PropTables.ids(e.names)
        val down = e.names[up]?.let(PropTables::aliases).orEmpty().filter { spec.name.containsMatchIn(it) }
            .firstNotNullOfOrNull { ids[it.replace(UP, "DOWNKEY")] } ?: return null
        val name = Regex(spec.name.pattern.replace("UPKEY", "DOWNKEY"))
        return down.takeIf { refusal(spec, ref, name, it, e.access[it], e.names, own) == null }
    }

    private val UP = Regex("UPKEY$")

    /**
     * Команды, увиденные при обучении: свойство только для записи стояло спокойно, а по положениям принимало значения команды — в
     * прямом или обратном порядке. Клавиши и коды режимов снимок не застаёт: они возвращаются в 0 раньше.
     */
    fun observe(
        action: LearnAction, names: Map<String, String>, idle: List<LearnSnapshot>, on: List<LearnSnapshot>, off: LearnSnapshot?
    ): List<ObservedCommand> {
        val spec = WriteAllow.of(action.id) ?: return emptyList()
        if (off == null || on.isEmpty() || idle.isEmpty()) return emptyList()
        val want = spec.values.map { it.toDouble() }
        return on.last().access.filterValues { it == 2 }.keys.sorted().filter { key ->
            val was = idle.map { it.values[key] }.toSet().singleOrNull() ?: return@filter false
            val seen = on.map { it.values[key] ?: return@filter false }
            val back = off.values[key]
            when (spec.kind) {
                WriteKind.LEVELS -> was !in want && (seen == want || seen == want.reversed()) && (back == spec.off.toDouble() || back == was)
                WriteKind.SETPOINT -> seen.all { it != was && setpoint(it) } && seen.toSet().size == seen.size && back != null && back !in seen
                else -> false
            } && commandRefusal(spec, key, 2, names, emptyList()) == null
        }.take(MAX_OBSERVED).map { ObservedCommand(it, names.getValue(it)) }
    }

    private const val MAX_OBSERVED = 10

    /** Свойства, похожие на команду [spec]: номер → откуда. Точное имя, затем замеченное, затем похожее. */
    fun candidates(spec: WriteSpec, e: DynamicWritePolicy.Env, b: LearnedBinding, own: Collection<LearnedBinding>): Map<String, CommandSource> {
        val ids = PropTables.ids(e.names)
        val out = LinkedHashMap<String, CommandSource>()
        PropTables.aliases(ReferenceNames.ALL.getValue(spec.refId)).mapNotNull { ids[it] }.forEach { out.putIfAbsent(it, CommandSource.NAME) }
        (b.observed.map { it.key } + b.related.filter { it.access == 2 }.map { it.key }).forEach { out.putIfAbsent(it, CommandSource.SEEN) }
        e.access.filterValues { it == 2 }.keys.sorted().forEach { out.putIfAbsent(it, CommandSource.TABLE) }
        return out.filterKeys { commandRefusal(spec, it, e.access[it], e.names, own) == null && (spec.downId == null || downOf(spec, it, e, own) != null) }
    }

    /** Что можно предложить на проверку. Код знает команду и она допустима — только её: обучение номер не переопределяет. */
    fun plans(spec: WriteSpec, e: DynamicWritePolicy.Env, own: Map<String, LearnedBinding>): List<CommandPlan> {
        val b = own[spec.action]?.takeIf(::readReady) ?: return emptyList()
        val static = DynamicWritePolicy.staticKnows(spec, e)
        val keys = if (static) mapOf(spec.refId to CommandSource.STATIC).filterKeys { e.access[it] == 2 } else candidates(spec, e, b, own.values)
        return keys.flatMap { (k, from) ->
            walks(spec, b).let { if (static) it.take(1) else it }.map { w ->
                CommandPlan(
                    spec, k, e.names[k] ?: ReferenceNames.ALL.getValue(spec.refId), PropId.type(k), 2, from, b.readKey, b.readName, w,
                    if (static) spec.downId else downOf(spec, k, e, own.values)
                )
            }
        }
    }

    /** Чтение проверено повтором и вернулось. Права записи это не даёт. */
    fun readReady(b: LearnedBinding): Boolean = b.verified && b.evidence == Evidence.TOGGLED && '@' !in b.readKey

    /** Уставка, которую понимает машина: 17…32 °C, шаг 0,5. */
    fun setpoint(v: Double): Boolean = ClimateMath.inRange(v) && ClimateMath.onGrid(v)

    /** Как пройти положения [b] командой [spec]. Пусто — нельзя, причина в [walkRefusal]. Второй вариант — обратный порядок. */
    fun walks(spec: WriteSpec, b: LearnedBinding): List<CommandWalk> = runCatching { build(spec, b) }.getOrDefault(emptyList())

    fun walkRefusal(spec: WriteSpec, b: LearnedBinding): String? =
        runCatching { build(spec, b) }.exceptionOrNull()?.message

    private fun build(spec: WriteSpec, b: LearnedBinding): List<CommandWalk> {
        fun need(ok: Boolean, text: String) = require(ok) { "$text — обучите функцию заново" }
        val reads = b.positions.map { it.value }
        need(reads.isNotEmpty() && reads.toSet().size == reads.size, "у разных положений одинаковые значения чтения")
        val labels = LearnCatalog.byId(spec.action)!!.positions
        fun back(send: Number) = CommandStep(BACK, send.toDouble(), b.before)
        when (spec.kind) {
            WriteKind.KEY -> {
                need(reads.size == 1 && reads[0] != b.before, "нужны два состояния: включено и выключено")
                return listOf(CommandWalk(listOf(CommandStep(b.positions[0].label, 1.0, reads[0])), back(1)))
            }
            WriteKind.SETPOINT -> {
                need(b.before !in reads && (reads + b.before).all(::setpoint), "уставки должны быть 17…32 °C с шагом 0,5")
                return listOf(CommandWalk(b.positions.map { CommandStep(it.label, it.value, it.value) }, back(b.before)))
            }
            WriteKind.STEPS -> {
                val rise = reads.map { it - b.before }
                need(rise == FAN_RISE, "скорости вентилятора 1, 3 и 5 дают не те значения чтения")
                return listOf(CommandWalk((1..rise.last().toInt()).map { CommandStep("скорость ${it + 1}", 1.0, b.before + it) }, back(1)))
            }
            WriteKind.LEVELS, WriteKind.MODE -> {
                val at = if (labels.size == 1) b.positions.take(if (reads.size == 1) 1 else 0) else labels.mapNotNull { l -> b.positions.singleOrNull { it.label == l } }
                need(at.size == labels.size && reads.size == labels.size, "отмечены не все положения: ${labels.joinToString(", ")}")
                fun steps(send: List<Int>) = at.zip(send) { p, v -> CommandStep(p.label, v.toDouble(), p.value) }
                if (spec.kind == WriteKind.MODE) {
                    val w = steps(spec.values)
                    val home = w.singleOrNull { it.read == b.before }
                    need(home != null, "исходное положение не среди отмеченных")
                    return listOf(CommandWalk(w, home!!.copy(label = BACK)))
                }
                need(b.before !in reads, "«выключено» не отличается от одного из положений")
                // Обратный порядок — только если само чтение при обучении шло наоборот.
                val natural = CommandWalk(steps(spec.values), back(spec.off))
                val turned = at.size > 1 && at.map { it.value }.zipWithNext().all { (x, y) -> x > y }
                return listOfNotNull(natural, CommandWalk(steps(spec.values.reversed()), back(spec.off)).takeIf { turned })
            }
        }
    }

    const val BACK = "исходное"
    /** Обучение вентилятора: скорость 1, затем 3 и 5; одно нажатие — одна ступень. */
    private val FAN_RISE = listOf(2.0, 4.0)
}

/** Посторонние узлы, которые от проверяемой команды меняться не должны. */
object Sensitive {
    private val WATCH = Regex(
        "^(BCM|PLG|PEPS|EPB|LAMP|DSM|LRSM|SWHC|ABM|CDC)_|^VCU_(GEAR|DRIVEMODE|VEHICLEMODE|HV_STATE|DRIVEREADY|REGENMODESTATUS)$|" +
            "^(AC_ONOFFSTATE|BMS_ONCCONST|BMS_AC_CHG_DISP|BMS_DISCHG_DISP|ESP_AVHSTANDBY|EPS_MODESTATUS)$|^WARN_.*(DOOR|WINDOW|LOCK|PORT|HOOD|TRUNK|TAILGATE)"
    )

    /** Состояния климата: сами по себе они меняются часто, поэтому следим за ними, только когда проверяем климат. */
    private val CLIMATE = setOf("AC_ONOFFSTATE", "AC_REARDEFROSTREQ", "AC_AIRLETMODE", "AC_DEFROSTMODE", "AC_AUTOMODE", "AC_ACINDICATOR")

    /** Меняются сами: счётчики сообщений, датчики света и погоды, шины, обмен с ключом. */
    private val JITTER = Regex("ROLLINGCOUNTER|ROLLCNT|CHECKSUM|TEMPERATURE|PRESSURE|HUMIDITY|SOLAR|_RLS_|TPMS|AUTH|SOC_")

    fun watched(name: String?, climate: Boolean = false): Boolean = name != null && PropTables.aliases(name).let { a ->
        a.any { WATCH.containsMatchIn(it) || climate && it in CLIMATE } && a.none { JITTER.containsMatchIn(it) }
    }

    /** Имена изменившихся или пропавших между [a] и [b]; [skip] — сама функция. */
    fun changed(a: LearnSnapshot, b: LearnSnapshot, names: Map<String, String>, skip: CommandPlan): List<String> =
        a.values.keys.filter { key ->
            val id = PropId.base(key)
            val name = names[id]
            watched(name, skip.spec.climate) && id != skip.key && id != skip.down && id != PropId.base(skip.readKey) &&
                PropTables.aliases(name!!).none { it in skip.spec.companions } && a.values[key] != b.values[key]
        }.map { key -> "${names[PropId.base(key)]} ${a.values[key]} → ${b.values[key] ?: "нет"}" }.sorted()
}
