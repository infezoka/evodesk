package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.DoorSignals
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Что нужно проверке команды от машины; в тестах — поддельное. */
interface CommandPort {
    /** Почему писать сейчас нельзя (едем, экран погас, включена автоматика…); null — можно. */
    fun blocked(): String?

    suspend fun snapshot(): LearnSnapshot

    /** Значение свойства; null — значения нет. */
    suspend fun read(key: String): Double?

    /** Поднять канал записи и взвести возврат на случай обрыва. null — готов, иначе причина. */
    suspend fun connect(): String?

    /** Отправить команду положения и дождаться ответа. [less] — клавиша «меньше» у пары. null — принята, иначе причина. */
    suspend fun send(step: CommandStep, less: Boolean = false): String?

    fun log(text: String)
}

/**
 * Проверка команды записью. Чистая последовательность, без Android.
 *
 * Два снимка покоя → каждое положение: команда, ожидание сигнала чтения, снимок посторонних узлов → возврат в исходное → снимок.
 * Засчитывается, только если сошлось всё. Если команду хотя бы пытались отправить, возврат идёт при любом исходе: при ошибке,
 * движении, отмене человеком.
 */
class CommandTest(
    private val plan: CommandPlan,
    private val names: Map<String, String>,
    private val port: CommandPort,
    private val confirmMs: Long = CONFIRM_MS,
    private val pollMs: Long = POLL_MS,
    private val settleMs: Long = SETTLE_MS
) {
    /** [reason] null — команда подтверждена. [restored] null — ничего не отправляли; false — возврат не подтверждён. */
    data class Outcome(val reason: String?, val restored: Boolean?) {
        val ok: Boolean get() = reason == null && restored == true
    }

    private class Stop(val why: String) : Exception(why)

    private val back = plan.walk.back
    private val kind = plan.spec.kind

    suspend fun run(): Outcome {
        try {
            before()
        } catch (s: Stop) {
            return Outcome(s.why, null)
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            return Outcome("машина не прочитана: ${text(t)}", null)
        }
        var why: String? = null
        var cancelled: CancellationException? = null
        try {
            guarded {
                // Режим, в котором функция уже стоит, проверит возврат: он уйдёт той же командой.
                for (step in plan.walk.steps.filterNot { plan.matches(back.read, it) }) {
                    port.blocked()?.let { throw Stop(it) }
                    port.log("отправляю ${plan.key} = ${RpmCapture.fmt(step.send)} «${step.label}»")
                    presses++
                    port.send(step)?.let { throw Stop("команда «${step.label}» не принята: $it") }
                    expect(step)
                    foreign(port.snapshot(), step, "после «${step.label}»")
                }
            }
        } catch (s: Stop) {
            why = s.why
        } catch (c: CancellationException) {
            cancelled = c
            why = "прервано"
        } catch (t: Throwable) {
            why = "связь с машиной оборвалась: ${text(t)}"
        }
        val restored = withContext(NonCancellable) { restore() }
        cancelled?.let {
            port.log("проверка прервана, исходное состояние ${if (restored) "возвращено" else "НЕ подтверждено"}")
            throw it
        }
        if (restored) {
            val left = try {
                settleForeign()
                foreign(port.snapshot(), back, "после возврата")
                null
            } catch (s: Stop) {
                s.why
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                "машина не прочитана: ${text(t)}"
            }
            why = listOfNotNull(why, left).distinct().joinToString("; ").ifEmpty { null }
        }
        if (why == null && !restored) why = "после возврата сигнал не стал исходным"
        return Outcome(why, restored)
    }

    private lateinit var calm: LearnSnapshot
    /** Сколько раз нажали клавишу: нечётное — что-то осталось переключённым. */
    private var presses = 0

    /** Клавиша своего сигнала не тронула, но переключила что-то рядом: второе нажатие вернёт и это. */
    private suspend fun settleForeign() {
        if (kind != WriteKind.KEY || presses % 2 == 0 || Sensitive.changed(calm, port.snapshot(), names, plan).isEmpty()) return
        withContext(NonCancellable) {
            give()
            delay(settleMs)
        }
    }

    private suspend fun before() {
        port.blocked()?.let { throw Stop(it) }
        val first = port.snapshot()
        calm = port.snapshot()
        for (key in listOfNotNull(plan.key, plan.down)) {
            val access = calm.access[PropId.base(key)]
            if (access != plan.access) throw Stop("машина не отдаёт $key как команду (access=${access ?: "нет"})")
        }
        needs(plan.spec, calm, names)?.let { throw Stop(it) }
        val now = calm.values[plan.readKey]
        if (!plan.matches(now, back)) throw Stop(
            "функция сейчас не в исходном положении: ${plan.readKey} = ${now?.let(RpmCapture::fmt) ?: "нет"}, нужно ${RpmCapture.fmt(back.read)}"
        )
        // Команда может оказаться от соседней зоны. Уставки равны — тот же возврат исправит и её.
        if (kind == WriteKind.SETPOINT && calm.values.any { (k, v) -> names[k] in ZONES && WriteRules.setpoint(v) && !plan.matches(v, back) })
            throw Stop("поставьте одинаковую уставку в обеих зонах и повторите")
        foreign(first, calm, "ещё до команды")
        port.connect()?.let { throw Stop("канал записи не готов: $it") }
        // Снимки и канал заняли секунды: перед записью спрашиваем ещё раз.
        port.blocked()?.let { throw Stop(it) }
    }

    /** [block] прерывается, как только писать стало нельзя: машина тронулась, экран погас. */
    private suspend fun guarded(block: suspend () -> Unit) = coroutineScope {
        val guard = launch {
            while (true) {
                port.blocked()?.let { throw Stop(it) }
                delay(pollMs)
            }
        }
        block()
        guard.cancel()
    }

    private suspend fun expect(step: CommandStep) {
        val got = wait(step)
        if (!plan.matches(got, step)) throw Stop(
            "после «${step.label}» сигнал ${plan.readKey} = ${got?.let(RpmCapture::fmt) ?: "нет значения"}, ждали ${RpmCapture.fmt(step.read)}"
        )
    }

    /** Последнее прочитанное значение: нужное или то, что осталось к концу срока. */
    private suspend fun wait(step: CommandStep): Double? {
        var left = confirmMs
        while (true) {
            val got = port.read(plan.readKey)
            if (plan.matches(got, step) || left <= 0L) return got
            delay(pollMs)
            left -= pollMs
        }
    }

    private fun foreign(now: LearnSnapshot, step: CommandStep, whenText: String) {
        foreign(calm, now, whenText)
        val got = now.values[plan.readKey]
        if (!plan.matches(got, step)) throw Stop("$whenText сигнал ${plan.readKey} не удержался: ${got?.let(RpmCapture::fmt) ?: "нет значения"}")
    }

    private fun foreign(a: LearnSnapshot, b: LearnSnapshot, whenText: String) {
        val other = Sensitive.changed(a, b, names, plan)
        if (other.isNotEmpty()) throw Stop("$whenText изменилось постороннее: ${other.take(3).joinToString("; ")}${if (other.size > 3) " и ещё ${other.size - 3}" else ""}")
    }

    private suspend fun restore(): Boolean {
        if (kind == WriteKind.LEVELS || kind == WriteKind.MODE || kind == WriteKind.SETPOINT) return restoreValue()
        // Нажатие могло ещё не дойти до сигнала: прочитали бы старое «выключено» и решили, что возвращать нечего.
        delay(settleMs)
        return if (kind == WriteKind.KEY) restoreKey() else restoreSteps()
    }

    /** Повтор числа безвреден: шлём сразу, не дожидаясь чтения, и ещё раз, если сигнал не вернулся. */
    private suspend fun restoreValue(): Boolean {
        repeat(2) {
            give()
            // Канал мог оборваться, и возврат сделал сторож: решает сигнал, а не ответ.
            if (plan.matches(settle(), back)) return true
        }
        return false
    }

    /**
     * Клавиша переключает: лишнее нажатие включило бы функцию снова. Жмём, только прочитав, что она не в исходном. Нет чтения —
     * не жмём: положение неизвестно, и об этом скажем человеку.
     */
    private suspend fun restoreKey(): Boolean {
        repeat(2) {
            val got = settle()
            if (plan.matches(got, back)) return true
            if (got == null) return false
            give()
        }
        return plan.matches(settle(), back)
    }

    /** По одной ступени вниз, каждую сверяем: «меньше» проверяется здесь же. */
    private suspend fun restoreSteps(): Boolean {
        repeat(plan.walk.steps.size + 1) {
            val got = try { port.read(plan.readKey) } catch (_: Throwable) { null } ?: return false
            if (plan.matches(got, back)) return true
            if (got < back.read) return false
            val next = back.copy(read = got - 1)
            if (give(less = true) != null) return plan.matches(settle(), back)
            if (!plan.matches(try { wait(next) } catch (_: Throwable) { null }, next)) return false
        }
        return false
    }

    private suspend fun give(less: Boolean = false): String? {
        presses++
        val sent = try { port.send(back, less) } catch (t: Throwable) { text(t) }
        port.log("возврат ${if (less) plan.down else plan.key} = ${RpmCapture.fmt(back.send)}" + (sent?.let { ": $it" } ?: ""))
        return sent
    }

    private suspend fun settle(): Double? = try { wait(back) } catch (_: Throwable) { null }

    private fun text(t: Throwable) = (t.message ?: t.javaClass.simpleName).take(160)

    companion object {
        const val CONFIRM_MS = 4_000L
        private val ZONES = setOf("AC_LEFTZONETEMP", "AC_RIGHTZONETEMP")
        const val POLL_MS = 200L
        const val SETTLE_MS = 1_500L

        /** Чего не хватает функции по снимку [s] (номера машины); сигнала нет — тоже отказ. */
        fun needs(spec: WriteSpec, s: LearnSnapshot, names: Map<String, String>): String? {
            val ids = PropTables.ids(names)
            return spec.needs.firstOrNull { n ->
                val v = PropTables.aliases(ReferenceNames.NAMES.getValue(n.id)).firstNotNullOfOrNull { ids[it] }?.let(s.values::get)
                v == null || if (n.value == null) v == 0.0 else v != n.value
            }?.text
        }
    }
}

/**
 * Двери, багажник, капот и замок по общему потоку. Снимки между положениями идут секунды, а открытая дверь должна остановить
 * проверку сразу. Первое увиденное значение — исходное; пропавший на миг сигнал изменением не считается. Дверь, багажник или капот
 * открыты с самого начала — проверку не начинаем: закрыли бы их посреди неё, и это сошло бы за изменение от команды.
 */
class DoorWatch {
    private val first = HashMap<String, Double>()

    /** Что изменилось с начала или открыто; null — ничего. */
    fun moved(raw: Map<String, Double>): String? = PARTS.firstOrNull { c ->
        val v = raw[c.id]
        v != null && first.getOrPut(c.id) { v } != v
    }?.let { "во время проверки изменилось: ${it.note.substringBefore(';')} (${it.name})" }
        ?: DOORS.firstOrNull { DoorSignals.open(raw[it.id]) == true }?.let { "закройте: ${it.note.substringBefore(';')} (${it.name})" }

    private companion object {
        val DOORS = DoorSignals.DOOR_CANDIDATES + DoorSignals.TRUNK_CANDIDATES + DoorSignals.FRUNK_CANDIDATES
        val PARTS = DOORS + DoorSignals.LOCK_CANDIDATES.map { it.copy(note = "замок дверей") }
    }
}

/** Можно ли сейчас писать: чистое решение по показаниям потока и состоянию приложения. */
data class CommandFacts(
    /** Возраст показаний, мс; null — потока нет. */
    val ageMs: Long?,
    val speedKmh: Int?,
    /** Селектор `VCU_GEAR`. */
    val gear: Int?,
    /** Машина включена ([com.evolute.evodeck.core.climate.ClimateSignals.ready]). */
    val ready: Boolean?,
    val screenOn: Boolean,
    /** Экран обучения открыт и виден; у обычной команды — null. */
    val visible: Boolean?,
    /** Какая автоматика сейчас сама управляет этой функцией. */
    val automation: String?
) {
    fun refusal(): String? = when {
        !screenOn || visible == false -> "экран закрыт — команда остановлена"
        automation != null -> "сначала выключите автоматику «$automation»"
        ageMs == null || ageMs !in 0..STALE_MS -> "нет свежих данных машины"
        speedKmh == null || speedKmh != 0 -> "машина должна стоять: скорость ${speedKmh ?: "неизвестна"}"
        gear != PARK -> "поставьте селектор в P"
        ready != true -> "включите зажигание"
        else -> null
    }

    companion object {
        /** `0x21400149`: P=15. */
        const val PARK = 15
        const val STALE_MS = 3_000L
    }
}
