package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames

/**
 * Право записи по выученной привязке. От `WriteGate` не зависит и на него не влияет: тот отвечает за номера, зашитые в код, и при
 * сдвинутой раскладке закрыт; здесь номер взят из этой же прошивки и проверен записью на этой же машине.
 *
 * По умолчанию запрещено всё. Разрешено, только если сошлось каждое условие, и все они проверяются заново при каждом обращении.
 */
object DynamicWritePolicy {
    const val MODEL_KEY = "ID_SAIOS_BRANCH_PROJECT"
    /** Так штатный адаптер называет передний и полный привод. */
    const val FRONT_WD = "F515"
    const val FOUR_WD = "F5154WD"
    private val MODELS = setOf(FRONT_WD, FOUR_WD)

    const val NOT_ALLOWED = "для этой функции запись по обучению не разрешена"
    const val NO_FIRMWARE = "прошивка не определена или изменилась с прошлой проверки"
    const val NO_MODEL = "модель машины не определена: штатный адаптер не ответил"
    const val NO_NAMES = "таблица имён прошивки не прочитана, без неё команду не опознать"
    const val NO_ACCESS = "список свойств машины не прочитан: откройте «Диагностику сигналов» и проверьте прошивку"

    /** Меньше знакомых имён — таблица чужая или обрывок, искать по ней команду нельзя. */
    const val MIN_NAMES = 50

    /** Обстановка: [firmware] — что стоит сейчас, [profile] — для чего сняты [names] и [access], [gate] — `WriteGate.refusal()`. */
    data class Env(
        val firmware: Firmware?,
        val profile: Firmware?,
        val names: Map<String, String>,
        /** Список свойств этой прошивки: номер → доступ. */
        val access: Map<String, Int>,
        val model: String?,
        val gate: String?,
        val device: String
    )

    /** Почему для [action] запись по обучению невозможна; null — можно искать, проверять и применять команду. */
    fun refusal(e: Env, action: String): String? = when {
        WriteAllow.of(action) == null -> NOT_ALLOWED
        e.firmware == null || e.firmware != e.profile || e.firmware.fingerprint.isBlank() || e.firmware.packages.isEmpty() -> NO_FIRMWARE
        e.model.isNullOrBlank() -> NO_MODEL
        e.model.trim() !in MODELS -> "машина ${e.model.trim().take(20)} неизвестна: запись по обучению запрещена"
        e.model.trim() == FOUR_WD && WriteAllow.of(action)?.other4wd != null ->
            "на полном приводе штатная система делает это иначе — ${WriteAllow.of(action)?.other4wd}. EvoDeck так пока не умеет"
        known(e.names) < MIN_NAMES -> NO_NAMES
        e.access.isEmpty() -> NO_ACCESS
        else -> null
    }

    private fun known(names: Map<String, String>): Int = PropTables.ids(names).let { ids ->
        ReferenceNames.ALL.count { (ref, n) -> PropTables.aliases(n).any { a -> ids[a]?.let { PropId.sameType(it, ref) } == true } }
    }

    /**
     * Действует ли сохранённая команда сейчас; null — действует. Файлу не верим: имя, тип, доступ, значения и сигнал чтения
     * сверяются с нынешней прошивкой и нынешней привязкой.
     */
    fun use(e: Env, action: String, own: Map<String, LearnedBinding>): String? {
        val b = own[action]
        val c = b?.command ?: return "команда не выучена"
        val spec = WriteAllow.of(action) ?: return NOT_ALLOWED
        return refusal(e, action) ?: when {
            c.writeVerifiedAtMs <= 0L -> "команда не проверена записью"
            c.device != e.device -> "команда проверена на другой машине"
            !WriteRules.readReady(b) || c.readKey != b.readKey -> "сигнал чтения с тех пор изменился"
            WriteRules.walks(spec, b).none { it.same(c.walk) } || c.type != PropId.type(c.key) -> "значения команды не те"
            c.access != 2 -> "это была не команда (access=${c.access})"
            c.name != e.names[c.key] -> "имя команды в прошивке другое"
            else -> WriteRules.commandRefusal(spec, c.key, e.access[c.key], e.names, own.values) ?: when {
                spec.downId == null -> if (c.down == null) null else "лишняя вторая команда"
                c.down == null || c.down != WriteRules.downOf(spec, c.key, e, own.values) -> "вторая команда пары изменилась"
                else -> null
            }
        }
    }

    /**
     * Обходится ли действие без обучения: код знает номер, таблица прошивки его подтверждает и `WriteGate` открыт. На полном приводе
     * у части функций команды другие, а таблица имён та же, поэтому там проверенная команда важнее номера из кода.
     */
    fun staticKnows(spec: WriteSpec, e: Env): Boolean =
        e.gate == null && e.model?.trim() != FOUR_WD && WriteRules.tableKnows(spec, e.names)
}

/** Какой номер слать. [command] — выученная команда целиком, null — номер из кода; [why] — почему выученная не взята. */
data class CommandRef(val key: String, val command: LearnedCommand? = null, val why: String? = null) {
    val learned: Boolean get() = command != null
}

object CommandResolver {
    /**
     * Статический путь — первым, если он допустим. Иначе проверенная команда, если прошла [DynamicWritePolicy.use]. Нет и её —
     * снова номер из кода, а пускать ли его, решает `WriteGate`, как до обучения.
     */
    fun resolve(spec: WriteSpec, e: DynamicWritePolicy.Env, own: Map<String, LearnedBinding>): CommandRef {
        if (DynamicWritePolicy.staticKnows(spec, e)) return CommandRef(spec.refId)
        val why = DynamicWritePolicy.use(e, spec.action, own) ?: return own.getValue(spec.action).command!!.let { CommandRef(it.key, it) }
        return CommandRef(spec.refId, why = why)
    }
}

/**
 * Команда для демона по выученному номеру. Собирается только в [LearnedRoute] и [CommandCheck]: произвольного номера сюда не
 * передать, а демон ещё раз сверяет действие, номер, тип, доступ и значение со своей таблицей.
 */
data class LearnedSend(
    val action: String,
    val key: String,
    /** `press` или значение. */
    val arg: String,
    /** Повтор после потерянного ответа безвреден. У клавиш — нет: вторая отменит первую. */
    val repeatable: Boolean,
    /** Выключение: его пропускаем и на ходу. */
    val off: Boolean = false
) {
    val line: String get() = "l $action $key $arg"
    val bind: String get() = "b $action $key"

    companion object {
        const val PRESS = "press"

        /** Команда [c] → что послать, чтобы сделать [step]; [down] — клавиша «меньше». */
        fun of(spec: WriteSpec, key: String, down: String?, step: CommandStep, less: Boolean = false, off: Boolean = false): LearnedSend = when (spec.kind) {
            WriteKind.KEY -> LearnedSend(spec.action, key, PRESS, false)
            WriteKind.STEPS -> if (less) LearnedSend(spec.action + ".down", requireNotNull(down), PRESS, false) else LearnedSend(spec.action + ".up", key, PRESS, false)
            WriteKind.SETPOINT -> LearnedSend(spec.action, key, step.send.toString(), true)
            WriteKind.LEVELS, WriteKind.MODE -> LearnedSend(spec.action, key, step.send.toInt().toString(), spec.kind == WriteKind.LEVELS, off)
        }
    }
}

/** Во что превращается строка статической команды (`s <номер> …`, `p <номер> …`), если номер в машине другой. */
sealed interface LearnedRoute {
    data class Send(val cmd: LearnedSend) : LearnedRoute
    /** Посылать нечего: паузу и сброс делает демон. */
    data class Nothing(val detail: String) : LearnedRoute
    data class Refuse(val why: String) : LearnedRoute

    companion object {
        /** null — обычный путь: команда не из белого списка или выученного номера нет; дальше решает `WriteGate`. */
        fun of(line: String, resolve: (WriteSpec) -> CommandRef): LearnedRoute? {
            val a = line.trim().split(Regex("\\s+"))
            if (a.size < 3 || a[0] !in setOf("s", "p")) return null
            val id = a[1].lowercase()
            val spec = WriteAllow.byRef(id)?.takeIf { it.via == WriteVia.HVAC_DAEMON } ?: return null
            val c = resolve(spec).command ?: return null
            val press = spec.kind == WriteKind.KEY || spec.kind == WriteKind.STEPS
            if (press != (a[0] == "p")) return Refuse("${spec.action}: для выученной команды такой записи нет")
            if (press) return Send(LearnedSend.of(spec, c.key, c.down, c.steps.first(), less = id == spec.downId))
            val v = a.getOrNull(4)?.toDoubleOrNull() ?: return Refuse("${spec.action}: значение не разобрано")
            val step = when (spec.kind) {
                WriteKind.SETPOINT -> CommandStep("", v, v).takeIf { WriteRules.setpoint(v) }
                WriteKind.MODE -> {
                    if (v == 0.0) return Nothing("код режима сбрасывает демон")
                    spec.values.indexOfFirst { it.toDouble() == v }.let(c.steps::getOrNull)
                }
                else -> if (v == spec.off.toDouble()) c.back else spec.values.indexOfFirst { it.toDouble() == v }.let(c.steps::getOrNull)
            } ?: return Refuse("${spec.action}: значение $v не проверено")
            return Send(LearnedSend.of(spec, c.key, null, step, off = spec.kind == WriteKind.LEVELS && step === c.back))
        }
    }
}
