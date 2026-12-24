package com.evolute.evodeck.scenario

/**
 * Минимальный JSON без внешних зависимостей.
 * Дерево: Map<String, Any?>, List<Any?>, String, Double, Boolean, null.
 */
internal object MiniJson {

    fun parse(text: String): Any? {
        val p = Parser(text)
        val v = p.value()
        p.ws()
        if (p.i != text.length) p.fail("лишние символы")
        return v
    }

    fun write(v: Any?): String = StringBuilder().also { write(v, it) }.toString()

    private fun write(v: Any?, sb: StringBuilder) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v)
            is Number -> {
                val d = v.toDouble()
                require(!d.isNaN() && !d.isInfinite()) { "json: число $d" }
                if (d == Math.rint(d) && Math.abs(d) < 1e15) sb.append(d.toLong()) else sb.append(d)
            }
            is String -> str(v, sb)
            is Map<*, *> -> {
                sb.append('{')
                v.entries.forEachIndexed { n, (k, x) ->
                    if (n > 0) sb.append(',')
                    str(k.toString(), sb); sb.append(':'); write(x, sb)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                v.forEachIndexed { n, x -> if (n > 0) sb.append(','); write(x, sb) }
                sb.append(']')
            }
            else -> throw IllegalArgumentException("json: тип ${v::class.java.name}")
        }
    }

    private fun str(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    private class Parser(val s: String) {
        var i = 0

        fun fail(msg: String): Nothing = throw IllegalArgumentException("json@$i: $msg")

        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

        fun value(): Any? {
            ws()
            if (i >= s.length) fail("конец данных")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else fail("символ '$c'")
            }
        }

        private fun lit(w: String, v: Any?): Any? {
            if (!s.startsWith(w, i)) fail("ожидалось $w")
            i += w.length
            return v
        }

        private fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(start, i).toDoubleOrNull() ?: fail("число")
        }

        private fun string(): String {
            i++ // "
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("незакрытая строка")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("escape")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'u' -> {
                                if (i + 4 > s.length) fail("\\u")
                                sb.append(s.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: fail("\\u"))
                                i += 4
                            }
                            else -> fail("escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun arr(): List<Any?> {
            i++ // [
            val out = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (true) {
                out += value()
                ws()
                if (i >= s.length) fail("незакрытый массив")
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> fail("ожидалось , или ]")
                }
            }
        }

        private fun obj(): Map<String, Any?> {
            i++ // {
            val out = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail("ожидался ключ")
                val k = string()
                ws()
                if (i >= s.length || s[i++] != ':') fail("ожидалось :")
                out[k] = value()
                ws()
                if (i >= s.length) fail("незакрытый объект")
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> fail("ожидалось , или }")
                }
            }
        }
    }
}
