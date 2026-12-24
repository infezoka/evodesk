package com.evolute.evodeck.core.dialplus

/**
 * Нормализация номера для звонка по Bluetooth (функция `dial_plus`, docs/DIAL-PLUS.md).
 *
 * Штатный набор com.seres.dialer теряет ведущий «+» у номеров из телефонной книги, и сеть
 * не принимает «79…» как международный номер. Те же правила применяет нативный хук
 * `evo-dialhook32.so` (native/inject/EvoDialHook.c):
 *  - «+…» — как есть (только пробелы по краям срезаем);
 *  - «8» + 10 цифр (8 912 …) — «+7» + 10 цифр;
 *  - «9» + 9 цифр (912 …, 10 цифр) — «+7» + номер;
 *  - 11–15 цифр, первая не 0 и не 8 — «+» спереди (79…, 375…, 49…);
 *  - иное (короткие, служебные, с `* # , ;`, «0…») — как есть.
 * Разделители ` -().` при проверке игнорируются; изменённый номер отдаётся без них.
 */
object DialNumber {

    private val SEPARATORS = Regex("[\\s\\-().]")
    private val DIGITS = Regex("^[0-9]+$")

    fun fixNumber(n: String?): String? {
        if (n == null) return null
        val s = n.trim()
        if (s.startsWith("+")) return s
        val d = s.replace(SEPARATORS, "")
        if (!DIGITS.matches(d)) return s
        if (d.length == 11 && d[0] == '8') return "+7" + d.substring(1)
        if (d.length == 10 && d[0] == '9') return "+7$d"
        if (d.length in 11..15 && d[0] != '0' && d[0] != '8') return "+$d"
        return s
    }

    /** true, если [fixNumber] меняет номер по существу (не только пробелы по краям). */
    fun needsFix(n: String?): Boolean {
        if (n == null) return false
        return fixNumber(n) != n.trim()
    }

    /** Номер в журнал: первые 2 и последние 2 символа, середина — «•». */
    fun maskNumber(v: String?): String {
        val s = v ?: "null"
        if (s.length <= 4) return s.replace(Regex("[0-9]"), "•")
        return s.take(2) + "•".repeat(s.length - 4) + s.takeLast(2)
    }
}
