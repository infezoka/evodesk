package com.evolute.evodeck.core.voice.own

import com.evolute.evodeck.core.voice.asr.AsrMode
import com.evolute.evodeck.core.voice.asr.Listened

/** [text] — на экран; [note] — в журнал, без текста фразы, адреса и названия песни. */
data class Outcome(val ok: Boolean, val text: String, val note: String = text)

/**
 * Одно нажатие 231 от начала до конца. Чистая логика: микрофон, окно и исполнение — за [Ports].
 *
 * Второе нажатие отменяет. Команда выполняется один раз и только по законченной фразе. Штатный помощник прошивки не зовётся ни при каком исходе.
 */
class VoiceFlow(private val ports: Ports) {

    enum class Stage { LISTENING, HEARD, CONFIRM, DONE, FAILED }

    interface Ports {
        /** Почему сейчас слушать нельзя (звонок, экран погас, нет модели); null — можно. */
        fun refusal(): String?

        /** Окно «Слушаю», служба с микрофоном, тишина от плеера. null — готово, иначе причина. */
        fun begin(): String?

        fun listen(mode: AsrMode, cancelled: () -> Boolean, partial: (String) -> Unit): Listened
        fun show(stage: Stage, text: String)

        /** Вопрос перед опасным действием; null — выполнять сразу. */
        fun question(action: VoiceAction): String?

        /** Почему опасное действие не выполнить: спрашивают до вопроса, чтобы не переспрашивать зря. */
        fun blocked(action: VoiceAction): Outcome?
        fun perform(action: VoiceAction, cancelled: () -> Boolean): Outcome
        fun note(line: String)

        /** Всегда, чем бы ни кончилось. */
        fun end()

        fun run(block: () -> Unit)
    }

    enum class Press { STARTED, CANCELLED }

    private class Turn {
        @Volatile var cancelled = false
        /** Ответ кнопкой на экране. */
        @Volatile var answer: Boolean? = null
        /** Команда уже ушла: отменять нечего. */
        @Volatile var sent = false
    }

    private var turn: Turn? = null

    val busy: Boolean get() = synchronized(this) { turn != null }

    fun press(): Press {
        val t = synchronized(this) {
            turn?.let {
                it.cancelled = true
                return Press.CANCELLED
            }
            Turn().also { turn = it }
        }
        ports.run {
            try {
                go(t)
            } catch (e: Throwable) {
                fail(e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { ports.end() }
                synchronized(this) { if (turn === t) turn = null }
            }
        }
        return Press.STARTED
    }

    fun cancel() = synchronized(this) { turn?.cancelled = true }

    /** Кнопки «Да»/«Нет» в окне вопроса. */
    fun answer(yes: Boolean) = synchronized(this) { turn?.answer = yes }

    private fun fail(why: String, note: String = why) {
        ports.show(Stage.FAILED, why.replaceFirstChar { it.uppercase() })
        ports.note("не вышло — $note")
    }

    private fun go(t: Turn) {
        ports.refusal()?.let { return fail(it) }
        ports.begin()?.let { return fail(it) }
        ports.show(Stage.LISTENING, "")
        val said = when (val r = ports.listen(AsrMode.PHRASE, { t.cancelled }) { ports.show(Stage.LISTENING, it) }) {
            is Listened.Said -> r
            Listened.Silence -> return fail("Ничего не услышал", "тишина")
            Listened.Cancelled -> return cancelled()
            is Listened.Failed -> return fail(r.reason)
        }
        val choice = Understanding.choose(said.heard)
        val action = choice.action
        ports.note(
            "распознано (${if (choice.byBook) "по словарю" else "свободно"}, слов ${choice.phrase.split(' ').count { it.isNotEmpty() }}, " +
                "запись ${said.audioMs} мс) → ${action.kind}"
        )
        ports.show(Stage.HEARD, choice.phrase)
        when (action) {
            is VoiceAction.Unknown -> return fail(quote(choice.phrase) + action.hint, "не понял")
            is VoiceAction.Refuse -> return fail(quote(choice.phrase) + action.reason, "отказ")
            else -> Unit
        }
        ports.blocked(action)?.let { return fail(it.text, it.note) }
        ports.question(action)?.let { q -> if (!confirmed(t, q)) return }
        if (t.cancelled) return cancelled()
        t.sent = true
        val r = ports.perform(action) { t.cancelled }
        ports.show(if (r.ok) Stage.DONE else Stage.FAILED, r.text)
        ports.note("${if (r.ok) "✓" else "✗"} ${action.kind}: ${r.note}")
    }

    private fun quote(phrase: String) = if (phrase.isBlank()) "" else "«$phrase»\n"

    private fun cancelled() {
        ports.show(Stage.FAILED, "Отменено")
        ports.note("отменено")
    }

    /** Согласие — только явное «да» или кнопка. Тишина, шум и непонятное слово — отказ. */
    private fun confirmed(t: Turn, question: String): Boolean {
        for (attempt in 1..2) {
            ports.show(Stage.CONFIRM, question)
            val r = ports.listen(AsrMode.CONFIRM, { t.cancelled || t.answer != null }) { }
            val yes = t.answer ?: if (r is Listened.Said) when (Understanding.answer(r.heard)) {
                Understanding.Answer.YES -> true
                Understanding.Answer.NO -> false
                Understanding.Answer.UNCLEAR -> null
            } else null
            if (t.cancelled) {
                cancelled()
                return false
            }
            if (yes == true) {
                ports.note("подтверждено ${if (t.answer != null) "кнопкой" else "голосом"}")
                return true
            }
            if (yes == false) break
            if (r is Listened.Failed) {
                fail(r.reason)
                return false
            }
        }
        fail("Не открываю: подтверждения не было", "без подтверждения")
        return false
    }
}
