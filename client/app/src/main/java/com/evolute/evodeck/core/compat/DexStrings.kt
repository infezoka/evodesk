package com.evolute.evodeck.core.compat

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Есть ли в APK строки, на которые рассчитаны хуки (имена классов, полей, окон). Таблица строк dex
 * отсортирована, поэтому поиск двоичный; код не загружается. Прежний поиск через shell не успевал за срок.
 */
object DexStrings {

    /** Найденные из [names]; null — в APK нет ни одного читаемого dex (вынесен в odex). */
    fun find(apk: String, names: List<String>): Set<String>? {
        val found = LinkedHashSet<String>()
        var seen = false
        ZipFile(apk).use { z ->
            for (e in z.entries().asSequence().filter { DEX.matches(it.name) }) {
                val dex = z.getInputStream(e).use { it.readBytes() }
                val b = runCatching { Dex(dex) }.getOrNull() ?: continue
                seen = true
                names.filterTo(found) { it !in found && b.has(it) }
                if (found.size == names.size) break
            }
        }
        return if (seen) found else null
    }

    private val DEX = Regex("classes[0-9]*\\.dex")

    /** [name] — ASCII: побайтовый порядок MUTF-8 для него совпадает с порядком таблицы. */
    internal class Dex(private val b: ByteArray) {
        private val u = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        private val count: Int
        private val offs: Int

        init {
            require(b.size > 0x40 && b[0] == 'd'.code.toByte() && b[1] == 'e'.code.toByte() && b[2] == 'x'.code.toByte())
            count = u.getInt(0x38)
            offs = u.getInt(0x3C)
            require(count >= 0 && offs >= 0 && offs + count * 4L <= b.size)
        }

        fun has(name: String): Boolean {
            var lo = 0
            var hi = count - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val c = compare(mid, name)
                if (c == 0) return true
                if (c < 0) lo = mid + 1 else hi = mid - 1
            }
            return false
        }

        private fun compare(i: Int, name: String): Int {
            var p = u.getInt(offs + 4 * i)
            while (b[p++] < 0) Unit // длина, uleb128
            for (ch in name) {
                val x = b[p++].toInt() and 0xFF
                if (x != ch.code) return x - ch.code
            }
            return b[p].toInt() and 0xFF
        }
    }
}
