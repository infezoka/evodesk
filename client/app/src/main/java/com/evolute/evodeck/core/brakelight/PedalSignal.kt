package com.evolute.evodeck.core.brakelight

import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.CarIds
import com.evolute.evodeck.core.compat.Firmware
import java.io.File

/**
 * Решение человека по итогам «Ловли сигнала педали» ([PedalCatch]). Действует только на той прошивке, где поймано:
 * после обновления под этим номером может быть другой сигнал. Влияет только на показ педали; ПТФ-стоп и поездки
 * читают штатный сигнал.
 */
data class PedalChoice(
    val firmware: String,
    /** Номер в самой машине; пусто — штатный сигнал проверку не прошёл, а замены нет. */
    val key: String,
    val name: String?,
    val released: Double,
    val pressed: Double,
    val delayMs: Int?,
    /** Почему не штатный сигнал. */
    val reason: String,
    val atMs: Long
) {
    val rejected: Boolean get() = key.isEmpty()

    /** Незнакомое значение — null: «нет данных», а не «свободна». */
    fun read(v: Double?): Boolean? = when (v) {
        null -> null
        pressed -> true
        released -> false
        else -> null
    }

    fun toText(): String = listOf(
        "firmware" to firmware, "key" to key, "name" to name.orEmpty(), "released" to released.toString(), "pressed" to pressed.toString(),
        "delay" to delayMs?.toString().orEmpty(), "reason" to reason, "at" to atMs.toString()
    ).joinToString("\n", postfix = "\n") { (k, v) -> "$k=" + v.replace('\n', ' ') }

    companion object {
        private val KEY = Regex("0x[0-9a-f]{8}")

        /** null — файл пуст или испорчен. */
        fun parse(text: String): PedalChoice? {
            val m = text.lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=').trim() }
            val key = m["key"] ?: return null
            if (key.isNotEmpty() && !KEY.matches(key)) return null
            val released = m["released"]?.toDoubleOrNull() ?: return null
            val pressed = m["pressed"]?.toDoubleOrNull() ?: return null
            if (key.isNotEmpty() && released == pressed) return null
            return PedalChoice(
                m["firmware"]?.takeIf { it.isNotEmpty() } ?: return null, key, m["name"]?.takeIf { it.isNotEmpty() }, released, pressed,
                m["delay"]?.toIntOrNull(), m["reason"].orEmpty(), m["at"]?.toLongOrNull() ?: 0L
            )
        }

        fun rejected(firmware: String, reason: String, atMs: Long) = PedalChoice(firmware, "", null, 0.0, 1.0, null, reason, atMs)

        /** Сборка и версии пакетов машины. Без номера правил проверки: обновление EvoDeck выбор не сбрасывает. */
        fun firmwareOf(fw: Firmware): String =
            "${fw.fingerprint}#" + Integer.toHexString(fw.packages.toSortedMap().toString().hashCode())
    }
}

enum class PedalOrigin { STOCK, CAUGHT, NONE }

/** Откуда приборка берёт педаль. [why] — для журнала и «Диагностики сигналов». */
data class PedalSource(val origin: PedalOrigin, val key: String?, val why: String, val choice: PedalChoice? = null) {

    /** Педаль по строке потока с номерами машины; [stock] — штатный сигнал, уже разобранный. */
    fun pressed(line: String, stock: Boolean?): Boolean? = when (origin) {
        PedalOrigin.STOCK -> stock
        PedalOrigin.CAUGHT -> choice?.read(value(line, choice.key))
        PedalOrigin.NONE -> null
    }

    val text: String
        get() = when (origin) {
            PedalOrigin.STOCK -> "штатный $key ($why)"
            PedalOrigin.CAUGHT -> "пойманный $key ${choice?.name ?: "без имени"} " +
                "${RpmCapture.fmt(choice!!.released)}→${RpmCapture.fmt(choice.pressed)} ($why)"
            PedalOrigin.NONE -> "нет ($why)"
        }

    companion object {
        const val STOCK_NAME = "VCU_BRAKEPEDALSTATE"

        val STOCK = PedalSource(PedalOrigin.STOCK, VehicleGateway.BRAKE_ID, STOCK_NAME)

        /** Подтверждённый выбор → штатный сигнал, если он в этой прошивке есть → ничего. Похожих не подбираем. */
        fun resolve(choice: PedalChoice?, firmware: String?, ids: CarIds): PedalSource {
            val mine = choice?.takeIf { it.firmware == firmware }
            if (mine != null) return if (mine.rejected) PedalSource(PedalOrigin.NONE, null, mine.reason, mine)
            else PedalSource(PedalOrigin.CAUGHT, mine.key, mine.reason, mine)
            val old = if (choice != null) "; прежний выбор ${choice.key.ifEmpty { "«нет данных»" }} — для другой прошивки" else ""
            val key = ids.actual(VehicleGateway.BRAKE_ID)
            return when {
                key == null -> PedalSource(PedalOrigin.NONE, null, "под номером педали другой сигнал$old")
                VehicleGateway.BRAKE_ID in ids.kept -> PedalSource(PedalOrigin.NONE, null, "$STOCK_NAME в таблице прошивки нет$old")
                else -> PedalSource(PedalOrigin.STOCK, key, STOCK_NAME + old)
            }
        }

        /** Значение [key] в строке потока; `ERR`, `null` и массивы — null. */
        fun value(line: String, key: String): Double? =
            when (val v = Regex("(?:^| )" + Regex.escape(key) + "=(\\S+)", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.lowercase()) {
                null -> null
                "true" -> 1.0
                "false" -> 0.0
                else -> v.toDoubleOrNull()?.takeIf { !it.isNaN() }
            }
    }
}

/** Файл, а не prefs: поток ведёт то основной процесс, то `:cluster`. */
class PedalChoiceStore(private val dir: File) {
    private val file get() = File(dir, FILE)

    fun get(): PedalChoice? = runCatching { PedalChoice.parse(file.readText()) }.getOrNull()

    fun set(c: PedalChoice) {
        val tmp = File(dir, "$FILE.tmp")
        tmp.writeText(c.toText())
        if (!tmp.renameTo(file)) {
            file.writeText(c.toText())
            tmp.delete()
        }
    }

    fun clear() {
        file.delete()
    }

    companion object {
        const val FILE = "pedal-signal.txt"
    }
}

/** Последние переходы педали — для «Диагностики сигналов». Первое значение переходом не считается. */
class PedalTrail(private val max: Int = 8) {
    data class Change(val atMs: Long, val pressed: Boolean?)

    private val items = ArrayDeque<Change>()
    private var seen = false
    private var last: Boolean? = null

    @Synchronized
    fun feed(atMs: Long, pressed: Boolean?) {
        if (seen && pressed != last) {
            if (items.size >= max) items.removeFirst()
            items.addLast(Change(atMs, pressed))
        }
        seen = true
        last = pressed
    }

    /** Новые сверху. */
    @Synchronized
    fun list(): List<Change> = items.reversed()

    /** Сигнал сменился: прежние переходы — не его. */
    @Synchronized
    fun reset() {
        items.clear()
        seen = false
        last = null
    }
}
