package com.evolute.evodeck.core.voice.own

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UnderstandingTest {

    private fun action(free: String, book: String, conf: Float = 1f) = Understanding.choose(Heard(free, book, conf)).action

    @Test
    fun bookFixesShortCommands() {
        assertEquals(VoiceAction.Music("моя волна"), action("включи мою ванну", "включи мою волну"))
        assertEquals(VoiceAction.Music("рок"), action("включи рот", "включи рок"))
        assertEquals(VoiceAction.Car("car.windows.close_all"), action("такая окна", "закрой окна"))
    }

    /** Словарь находит команду и там, где её не было: свободный текст другой — не верим. */
    @Test
    fun bookDoesNotStealAddresses() {
        assertEquals(VoiceAction.Navi("аэропорт шереметьево", true), action("поехали в аэропорт шереметьево", "поехали на работу"))
        assertTrue(action("какая завтра погода", "назад") is VoiceAction.Unknown)
        assertTrue(action("", "закрой окна") is VoiceAction.Unknown)
        assertTrue(action("такая окна", "закрой окна", 0.4f) !is VoiceAction.Car)
        assertTrue(action("закрой окна кроме моего", "закрой окна [unk]") !is VoiceAction.Car)
    }

    @Test
    fun refusalBeatsTheBook() {
        assertTrue(action("не закрывай окна", "закрой окна") is VoiceAction.Refuse)
        assertTrue(action("приоткрой окно", "открой окно") is VoiceAction.Refuse)
    }

    @Test
    fun longerFreeTextWins() {
        assertEquals(VoiceAction.Music("для сна"), action("включи музыку для сна", "включи музыку"))
        assertTrue(action("закрой окна кроме моего", "закрой окна") is VoiceAction.Refuse)
        assertTrue(action("он открыл окно и закричал", "открой окно") is VoiceAction.Unknown)
    }

    @Test
    fun onlyClearYesOpens() {
        fun a(free: String, book: String, c: Float = 1f) = Understanding.answer(Heard(free, book, c))
        assertEquals(Understanding.Answer.YES, a("да", "да"))
        assertEquals(Understanding.Answer.YES, a("да открывает", "да открывай"))
        assertEquals(Understanding.Answer.NO, a("нет", "нет"))
        assertEquals("слова разошлись — не открываем", Understanding.Answer.NO, a("нет", "да"))
        for (h in listOf(a("", ""), a("да", "да", 0.6f), a("так", "так"), a("да", "да [unk]"), a("дай", "да дай"))) assertEquals(Understanding.Answer.UNCLEAR, h)
    }

    /**
     * Настоящие ответы vosk-model-small-ru-0.22 на синтезированную речь: четыре голоса, чисто и с шумом дороги 15 и 8 дБ (docs/VOICE-OWN.md).
     * Столбцы: сказано, свободный проход, словарный, уверенность.
     */
    private val rows = javaClass.classLoader!!.getResource("voice/voice-own.tsv")!!.readText().lines().filter { it.isNotBlank() }.map { it.split('\t') }

    @Test
    fun realRecognizerOutput() {
        val wrong = ArrayList<String>()
        var right = 0
        for ((said, free, book, conf) in rows) {
            val want = VoiceClassifier.classify(said)
            val got = action(free, book, conf.toFloat())
            if (got == want) right++ else wrong += "$said → $got (слышно «$free» / «$book» $conf)"
        }
        val share = right * 100 / rows.size
        assertTrue("верно $share % из ${rows.size}\n" + wrong.joinToString("\n"), share >= 80)
    }

    /** Главное: ни одна запись не сдвигает окна, люк или шторку, если этого не просили. */
    @Test
    fun carMovesOnlyWhenAsked() {
        for ((said, free, book, conf) in rows) {
            val got = action(free, book, conf.toFloat()) as? VoiceAction.Car ?: continue
            assertEquals("$said («$free» / «$book»)", VoiceClassifier.classify(said), got)
        }
        assertFalse(rows.isEmpty())
    }
}
