package com.evolute.evodeck.core.voice.own

/**
 * Два прохода по одной записи: свободный ([Heard.free]) и по словарю команд ([Heard.command]). Свободный нужен адресам и названиям, но
 * короткую команду путает («включи мою ванну»); словарный команду слышит верно, зато находит её и там, где её не было («поехали в аэропорт…»
 * → «поехали на работу»). Поэтому словарный берём, только если он совпал с командой целиком, модель в нём уверена и свободный проход услышал
 * похожее. Пороги подобраны на записях `voice-own.tsv` (docs/VOICE-OWN.md).
 */
data class Heard(val free: String, val command: String = "", val confidence: Float = 0f)

object Understanding {

    const val CONFIDENCE_MIN = 0.7f
    const val SIMILAR_MIN = 0.5

    data class Choice(val phrase: String, val action: VoiceAction, val byBook: Boolean)

    fun choose(h: Heard): Choice {
        val free = VoiceClassifier.normalize(h.free)
        val said = VoiceClassifier.normalize(h.command)
        val own = VoiceClassifier.classify(free)
        val book = CommandBook.phrases[said]
        if (book != null && h.confidence >= CONFIDENCE_MIN && "[unk]" !in h.command && similar(free, said) >= SIMILAR_MIN && !contradicts(own, book, free, said)) {
            return Choice(said, book, byBook = true)
        }
        return Choice(free, own, byBook = false)
    }

    /**
     * Свободный проход услышал больше. «Приоткрой окно» и «не закрывай окна» словарь сводит к «открой окно» и «закрой окна», «закрой окна кроме
     * моего» — к «закрой окна», «включи музыку для сна» — к «включи музыку».
     */
    private fun contradicts(own: VoiceAction, book: VoiceAction, free: String, said: String): Boolean = when (book) {
        is VoiceAction.Car -> own is VoiceAction.Refuse || words(free) > words(said) + 1
        is VoiceAction.Music -> book.query.isEmpty() && !book.inNavi && own is VoiceAction.Music && own.query.isNotEmpty()
        else -> false
    }

    private fun words(s: String): Int = s.split(' ').count { it.isNotEmpty() }

    /** 0…1: доля совпавших букв без пробелов (расстояние Левенштейна). */
    fun similar(a: String, b: String): Double {
        val x = a.replace(" ", "")
        val y = b.replace(" ", "")
        val max = maxOf(x.length, y.length)
        if (max == 0) return 0.0
        var row = IntArray(y.length + 1) { it }
        for (i in x.indices) {
            val next = IntArray(y.length + 1)
            next[0] = i + 1
            for (j in y.indices) next[j + 1] = minOf(next[j] + 1, row[j + 1] + 1, row[j] + if (x[i] == y[j]) 0 else 1)
            row = next
        }
        return 1.0 - row[y.length].toDouble() / max
    }

    enum class Answer { YES, NO, UNCLEAR }

    /** Согласие открыть: только слово из [CommandBook.YES] целиком и с высокой уверенностью. Всё прочее — не согласие. */
    fun answer(h: Heard): Answer {
        val said = VoiceClassifier.normalize(h.command)
        val free = VoiceClassifier.normalize(h.free)
        return when {
            said in CommandBook.NO || free in CommandBook.NO -> Answer.NO
            "[unk]" !in h.command && said in CommandBook.YES && h.confidence >= YES_CONFIDENCE_MIN -> Answer.YES
            else -> Answer.UNCLEAR
        }
    }

    const val YES_CONFIDENCE_MIN = 0.9f
}
