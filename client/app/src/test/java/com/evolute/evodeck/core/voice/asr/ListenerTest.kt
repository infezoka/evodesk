package com.evolute.evodeck.core.voice.asr

import com.evolute.evodeck.core.voice.own.Heard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class ListenerTest {

    /** Микрофон без железа: столько-то мс звука, дальше — конец записи или тишина. */
    private class FakeMic(val ms: Long = Long.MAX_VALUE, val refuse: String? = null, val mute: String? = null) : PcmSource {
        val closed = AtomicBoolean()
        var sent = 0L
        override fun start() = refuse
        override fun read(buf: ShortArray): Int {
            if (closed.get() || sent >= ms) return -1
            sent += buf.size * 1000L / PcmSource.RATE
            Thread.sleep(1)
            return buf.size
        }
        override fun muted() = mute
        override fun close() = closed.set(true)
    }

    /** Распознаватель по расписанию: «к 500 мс слышно …». */
    private class FakeEngine(val script: List<Pair<Long, String>>, val final: Heard, val broken: String? = null, val loadMs: Long = 0) : AsrEngine {
        override val name = "fake"
        var opened = 0
        var closed = 0
        var finished = 0
        override fun problem() = broken
        override fun open(mode: AsrMode): AsrStream {
            opened++
            Thread.sleep(loadMs)
            return object : AsrStream {
                var ms = 0L
                override fun feed(pcm: ShortArray, size: Int) { ms += size * 1000L / PcmSource.RATE }
                override fun partial() = script.lastOrNull { it.first <= ms }?.second.orEmpty()
                override fun finish(): Heard { finished++; return final }
                override fun close() { closed++ }
            }
        }
    }

    private val words = listOf(500L to "закрой", 900L to "закрой окна")

    @Test
    fun phraseEndsByPauseAndMicIsReleased() {
        val mic = FakeMic()
        val e = FakeEngine(words, Heard("закрой окна", "закрой окна", 1f))
        val seen = ArrayList<String>()
        val r = Listener(e) { mic }.listen(AsrMode.PHRASE, SpeechEnd(), { false }, partial = { seen += it })
        assertEquals(Listened.Said(Heard("закрой окна", "закрой окна", 1f), 2_200), r)
        assertEquals("закрой", seen.first())
        assertTrue(mic.closed.get())
        assertEquals(1, e.closed)
    }

    /** Пока грузится модель, микрофон уже пишет: начало фразы не пропадает. */
    @Test
    fun soundIsKeptWhileModelLoads() {
        val mic = FakeMic()
        val e = FakeEngine(words, Heard("закрой окна"), loadMs = 300)
        val r = Listener(e) { mic }.listen(AsrMode.PHRASE, SpeechEnd(), { false })
        assertEquals(2_200, (r as Listened.Said).audioMs)
        assertTrue(mic.sent > 2_200)
    }

    @Test
    fun silence() {
        val r = Listener(FakeEngine(emptyList(), Heard(""))) { FakeMic() }.listen(AsrMode.PHRASE, SpeechEnd(), { false })
        assertEquals(Listened.Silence, r)
    }

    @Test
    fun endlessTalkIsCutAtTenSeconds() {
        val chatter = (1..200).map { it * 100L to "слово $it" }
        val r = Listener(FakeEngine(chatter, Heard("слова"))) { FakeMic() }.listen(AsrMode.PHRASE, SpeechEnd(), { false })
        assertEquals(10_000, (r as Listened.Said).audioMs)
    }

    /** Отмена: разбирать нечего, микрофон закрыт. */
    @Test
    fun cancelStopsWithoutResult() {
        val mic = FakeMic()
        val e = FakeEngine(words, Heard("закрой окна"))
        val r = Listener(e) { mic }.listen(AsrMode.PHRASE, SpeechEnd(), { mic.sent > 700 })
        assertEquals(Listened.Cancelled, r)
        assertEquals("частичный текст не результат", 0, e.finished)
        assertTrue(mic.closed.get())
        assertEquals(1, e.closed)
    }

    @Test
    fun reasonsAreReported() {
        fun run(e: FakeEngine, m: FakeMic, stop: () -> String? = { null }) = Listener(e) { m }.listen(AsrMode.PHRASE, SpeechEnd(), { false }, stop = stop)
        val ok = FakeEngine(words, Heard("закрой окна"))
        assertEquals(Listened.Failed("нет модели"), run(FakeEngine(words, Heard(""), broken = "нет модели"), FakeMic()))
        assertEquals(Listened.Failed("микрофон занят"), run(ok, FakeMic(refuse = "микрофон занят")))
        assertEquals(Listened.Failed("тишина"), run(ok, FakeMic(mute = "тишина")))
        val call = FakeMic()
        assertEquals(Listened.Failed("звонок"), run(ok, call) { if (call.sent > 300) "звонок" else null })
        assertTrue(call.closed.get())
        assertFalse("без микрофона распознаватель не нужен", FakeEngine(words, Heard("")).also { run(it, FakeMic(refuse = "занят")) }.opened > 0)
    }

    @Test
    fun speechEnd() {
        val end = SpeechEnd(settleMs = { if (it == "до") 2_500 else 1_000 })
        assertEquals(SpeechEnd.Verdict.GOING, end.see(4_900, ""))
        assertEquals(SpeechEnd.Verdict.GOING, end.see(5_000, "до"))
        assertEquals("на предлоге ждём дольше", SpeechEnd.Verdict.GOING, end.see(7_000, "до"))
        assertEquals("текст вырос — отсчёт заново", SpeechEnd.Verdict.GOING, end.see(7_400, "до дома"))
        assertEquals(SpeechEnd.Verdict.DONE, end.see(8_400, "до дома"))
        assertEquals(SpeechEnd.Verdict.SILENCE, SpeechEnd().see(5_000, " "))
    }

    @Test
    fun voskAnswers() {
        val json = """{ "result" : [{ "conf" : 0.81, "end" : 1.2, "start" : 0.6, "word" : "закрой" }, { "conf" : 1.000000, "word" : "окна" }], "text" : "закрой окна" }"""
        assertEquals("закрой окна", VoskJson.text(json))
        assertEquals(0.81f, VoskJson.confidence(json)!!, 0.001f)
        assertEquals("закр", VoskJson.text("""{ "partial" : "закр" }""", "partial"))
        assertEquals("", VoskJson.text("""{ "text" : "" }"""))
        assertEquals(null, VoskJson.confidence("""{ "text" : "" }"""))
        assertEquals("""["да","нет","[unk]"]""", VoskJson.grammar(listOf("да", "нет")))
    }
}
