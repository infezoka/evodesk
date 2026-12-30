package com.evolute.evodeck.core.voice.own

/** Распознаватель пишет числа словами; адресу и температуре нужны цифры: «дом двадцать пять» → «дом 25», «восьмого марта» → «8 марта». */
object SpokenNumbers {

    private val UNITS = mapOf(
        "ноль" to 0, "один" to 1, "одна" to 1, "два" to 2, "две" to 2, "три" to 3, "четыре" to 4, "пять" to 5, "шесть" to 6, "семь" to 7,
        "восемь" to 8, "девять" to 9
    )
    private val TEENS = mapOf(
        "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14, "пятнадцать" to 15,
        "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18, "девятнадцать" to 19
    )
    private val TENS = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50, "шестьдесят" to 60, "семьдесят" to 70, "восемьдесят" to 80,
        "девяносто" to 90
    )
    private val HUNDREDS = mapOf("сто" to 100, "двести" to 200, "триста" to 300, "четыреста" to 400, "пятьсот" to 500)

    /** Только в датах: «Первого мая» и «Девятого января» — улицы, а «первого» само по себе — не число. */
    private val ORDINALS = mapOf(
        "первого" to 1, "второго" to 2, "третьего" to 3, "четвертого" to 4, "пятого" to 5, "шестого" to 6, "седьмого" to 7, "восьмого" to 8,
        "девятого" to 9, "десятого" to 10, "одиннадцатого" to 11, "двенадцатого" to 12, "двадцатого" to 20, "тридцатого" to 30
    )
    private val MONTHS = setOf(
        "января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря"
    )

    fun toDigits(text: String): String {
        val w = text.split(' ').filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        var i = 0
        while (i < w.size) {
            val date = dateAt(w, i)
            if (date != null) {
                out += date.first.toString()
                i += date.second
                continue
            }
            val n = numberAt(w, i)
            if (n == null) out += w[i++] else {
                out += n.first.toString()
                i += n.second
            }
        }
        return out.joinToString(" ").replace(Regex("(\\d+) дробь (\\d+)"), "$1/$2")
    }

    /** Первое число фразы: «поставь двадцать два градуса» → 22. */
    fun first(text: String): Int? = Regex("\\d+").find(toDigits(text))?.value?.toIntOrNull()

    /** Число и сколько слов оно заняло. */
    private fun numberAt(w: List<String>, at: Int): Pair<Int, Int>? {
        var i = at
        var sum = 0
        HUNDREDS[w[i]]?.let { sum += it; i++ }
        val rest = w.getOrNull(i)
        val teen = TEENS[rest]
        val ten = TENS[rest]
        when {
            teen != null -> { sum += teen; i++ }
            ten != null -> {
                sum += ten
                i++
                UNITS[w.getOrNull(i)]?.takeIf { it > 0 }?.let { sum += it; i++ }
            }
            else -> UNITS[rest]?.takeIf { it > 0 || i == at }?.let { sum += it; i++ }
        }
        return if (i == at) null else sum to i - at
    }

    private fun dateAt(w: List<String>, at: Int): Pair<Int, Int>? {
        val ten = TENS[w[at]]
        val ordinal = ORDINALS[w.getOrNull(if (ten == null) at else at + 1)] ?: return null
        val used = if (ten == null) 1 else 2
        if (w.getOrNull(at + used) !in MONTHS || ten != null && ordinal > 9) return null
        return (ten ?: 0) + ordinal to used
    }
}
