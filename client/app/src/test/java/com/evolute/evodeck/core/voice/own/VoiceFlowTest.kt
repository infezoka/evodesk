package com.evolute.evodeck.core.voice.own

import com.evolute.evodeck.core.voice.asr.AsrMode
import com.evolute.evodeck.core.voice.asr.Listened
import com.evolute.evodeck.core.voice.own.VoiceFlow.Press
import com.evolute.evodeck.core.voice.own.VoiceFlow.Stage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceFlowTest {

    private class Fake(vararg answers: Listened) : VoiceFlow.Ports {
        val queue = ArrayDeque(answers.toList())
        var refusal: String? = null
        var begin: String? = null
        var block: Outcome? = null
        var onListen: (AsrMode, () -> Boolean, (String) -> Unit) -> Listened? = { _, _, _ -> null }
        val modes = ArrayList<AsrMode>()
        val done = ArrayList<VoiceAction>()
        val shown = ArrayList<Pair<Stage, String>>()
        val notes = ArrayList<String>()
        var ends = 0
        var held: (() -> Unit)? = null
        var hold = false
        override fun refusal() = refusal
        override fun begin() = begin
        override fun listen(mode: AsrMode, cancelled: () -> Boolean, partial: (String) -> Unit): Listened {
            modes += mode
            return onListen(mode, cancelled, partial) ?: queue.removeFirstOrNull() ?: Listened.Silence
        }
        override fun show(stage: Stage, text: String) { shown += stage to text }
        override fun question(action: VoiceAction) = VoiceCar.question(action)
        override fun blocked(action: VoiceAction) = block
        override fun perform(action: VoiceAction, cancelled: () -> Boolean): Outcome { done += action; return Outcome(true, "сделано") }
        override fun note(line: String) { notes += line }
        override fun end() { ends++ }
        override fun run(block: () -> Unit) { if (hold) held = block else block() }
    }

    private fun said(t: String, c: Float = 1f) = Listened.Said(Heard(t, t, c), 1_500)
    private val open = VoiceAction.Car("car.windows.open_all")

    @Test
    fun oneCommandPerPress() {
        val p = Fake(said("закрой окна"))
        assertEquals(Press.STARTED, VoiceFlow(p).press())
        assertEquals(listOf<VoiceAction>(VoiceAction.Car("car.windows.close_all")), p.done)
        assertEquals("закрытие не переспрашиваем", listOf(AsrMode.PHRASE), p.modes)
        assertEquals(listOf(Stage.LISTENING, Stage.HEARD, Stage.DONE), p.shown.map { it.first })
        assertEquals(1, p.ends)
    }

    /** Частичный текст показывается, но не выполняется. */
    @Test
    fun partialTextDoesNothing() {
        val p = Fake()
        p.onListen = { _, _, partial -> partial("открой окна"); partial("закрой окна"); Listened.Cancelled }
        VoiceFlow(p).press()
        assertTrue(p.done.isEmpty())
        assertTrue(p.shown.any { it.second == "закрой окна" })
    }

    @Test
    fun secondPressCancels() {
        val p = Fake().apply { hold = true }
        val f = VoiceFlow(p)
        assertEquals(Press.STARTED, f.press())
        assertTrue(f.busy)
        assertEquals(Press.CANCELLED, f.press())
        p.onListen = { _, cancelled, _ -> if (cancelled()) Listened.Cancelled else said("закрой окна") }
        p.held!!()
        assertTrue(p.done.isEmpty())
        assertEquals("Отменено", p.shown.last().second)
        assertFalse(f.busy)
        assertEquals("третье — снова слушаем", Press.STARTED, f.press())
    }

    /** Отмена пришла, когда фраза уже разобрана, но команда ещё не ушла. */
    @Test
    fun cancelBeforeCommand() {
        val p = Fake()
        lateinit var f: VoiceFlow
        p.onListen = { _, _, _ -> f.press(); said("закрой окна") }
        f = VoiceFlow(p)
        f.press()
        assertTrue(p.done.isEmpty())
    }

    @Test
    fun openingNeedsYes() {
        fun run(vararg l: Listened) = Fake(said("открой окна"), *l).also { VoiceFlow(it).press() }
        run(said("да")).let { assertEquals(listOf<VoiceAction>(open), it.done); assertEquals(listOf(AsrMode.PHRASE, AsrMode.CONFIRM), it.modes) }
        assertEquals("со второго раза", 1, run(Listened.Silence, said("открывай")).done.size)
        for (no in listOf(said("нет"), said("отмена"))) run(no).let { assertTrue(it.done.isEmpty()); assertEquals(2, it.modes.size) }
        for (l in listOf(listOf(Listened.Silence, Listened.Silence), listOf(said("да", 0.5f), said("так")), listOf(Listened.Failed("звонок")), listOf(said("открой окна"), said("дом")))) {
            val p = run(*l.toTypedArray())
            assertTrue("$l", p.done.isEmpty())
            assertEquals(Stage.FAILED, p.shown.last().first)
        }
    }

    @Test
    fun buttonsAnswerToo() {
        for (yes in listOf(true, false)) {
            val p = Fake()
            lateinit var f: VoiceFlow
            p.onListen = { mode, cancelled, _ ->
                if (mode == AsrMode.PHRASE) said("открой люк") else { f.answer(yes); assertTrue(cancelled()); Listened.Cancelled }
            }
            f = VoiceFlow(p)
            f.press()
            assertEquals(if (yes) 1 else 0, p.done.size)
        }
    }

    /** Закрыто прошивкой, нет разрешения, не P: не спрашиваем и не выполняем. */
    @Test
    fun blockedIsNotAsked() {
        val p = Fake(said("открой люк")).apply { block = Outcome(false, "Команда закрыта на этой прошивке") }
        VoiceFlow(p).press()
        assertTrue(p.done.isEmpty())
        assertEquals(1, p.modes.size)
        assertEquals("Команда закрыта на этой прошивке", p.shown.last().second)
    }

    @Test
    fun refusalsAndFailuresAlwaysEnd() {
        val cases = listOf(
            Fake().apply { refusal = "идёт звонок" }, Fake().apply { begin = "микрофон занят" }, Fake(Listened.Silence), Fake(Listened.Failed("микрофон занят")),
            Fake(said("расскажи анекдот")), Fake(said("открой багажник")), Fake().apply { onListen = { _, _, _ -> error("сбой") } }
        )
        for (p in cases) {
            val f = VoiceFlow(p)
            f.press()
            assertTrue(p.done.isEmpty())
            assertEquals(Stage.FAILED, p.shown.last().first)
            assertEquals(1, p.ends)
            assertFalse(f.busy)
        }
    }

    /** В журнале — вид команды, а не сказанное. */
    @Test
    fun journalHasNoPhrase() {
        for (t in listOf("поехали на улицу попова дом семь", "поставь песню группа крови", "расскажи анекдот про вовочку")) {
            val p = Fake(said(t))
            VoiceFlow(p).press()
            val log = p.notes.joinToString("\n").lowercase()
            for (w in listOf("попова", "крови", "вовочк", "анекдот")) assertFalse(log, w in log)
            assertTrue(log, "распознано (" in log)
        }
    }

    @Test
    fun pauseLengthDependsOnPhrase() {
        assertTrue(OwnVoice.settle("закрой окна") < OwnVoice.settle("поехали на улицу попова"))
        assertTrue(OwnVoice.settle("проложи маршрут до") > OwnVoice.settle("поехали на улицу попова"))
        assertTrue("бывает «в навигаторе»", OwnVoice.settle("включи музыку") > OwnVoice.settle("закрой окна"))
    }
}
