package com.evolute.evodeck.core.adas

import java.util.Base64
import java.util.Locale

/**
 * Разбор ADAS-объектов PPS приборки (`/pps/vehicle/mcu2soc`) из текста, снятого `cat`. Раскладка — по коду
 * `sai_clusterhmi` прошивки SW2.29.C (internal ADAS notes), на машине не сверена. Сам ничего не читает и не пишет.
 */
object AdasPps {
    const val WARN = "McuToSocAdasWarn"
    const val SCENE = "AdasData"
    const val LAMPS = "LampData"
    const val PARKING = "RadarData"
    const val GAUGES = "GaugesData"

    /** Длина полезной нагрузки каждого объекта: другая — другая прошивка, не разбираем. */
    private val SIZE = mapOf(WARN to 2, SCENE to 70, LAMPS to 10, PARKING to 12, GAUGES to 8)

    /** Файлы приборки, по коду которых составлены таблицы (SW2.29.C_260112), и их SHA-256. */
    val HMI = linkedMapOf(
        "sai_clusterhmi" to "c35f15b9605a1d078241a2919ca976bbbbe58ea6bd9d854fd375d01ce44f5c2b",
        "laneline.kzb" to "a2af740ccd5ea8c64496e46eadfa77eea6ded6b99b9a70687bd56579f4e19784",
        "warningmsg.kzb" to "6045dda17ff9aa5d99c2a37dbbb2bb295c00a3a49df41b55e8735d6c64c29fe5"
    )

    private const val TARGETS_AT = 16
    private const val TARGET_BYTES = 6
    private const val TARGET_COUNT = 9

    /**
     * Цель на сцене приборки. [kind] — код прошивки: 1 — машина (в местах C, F, I — пешеход), 2 — двухколёсный,
     * 3 — грузовик или автобус; [color]: 0 — серая, 1 — синяя (ведём), 2 — красная (опасность). Сторону по знаку
     * [sideM] не проверяли.
     */
    data class Target(val slot: Char, val kind: Int, val color: Int, val aheadM: Double, val sideM: Double)

    /** `Имя:json:{"len":2,"value":"/wA="}` → байты; строки нет, base64 битый или длина чужая — null. */
    fun bytes(text: String, key: String): ByteArray? {
        val json = Regex("(?:^|\\n)\\s*" + Regex.escape(key) + ":json:(\\{[^\\r\\n]*\\})").findAll(text).lastOrNull()
            ?.groupValues?.get(1) ?: return null
        val b64 = Regex("\"value\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)?.replace("\\/", "/") ?: return null
        return runCatching { Base64.getDecoder().decode(b64) }.getOrNull()?.takeIf { it.size == SIZE[key] }
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xff
    private fun u16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)

    fun targets(b: ByteArray): List<Target> = if (b.size != SIZE[SCENE]) emptyList() else (0 until TARGET_COUNT).mapNotNull { n ->
        val o = TARGETS_AT + n * TARGET_BYTES
        val type = u8(b, o)
        if (type and 0x0f == 0) null
        else Target('A' + n, type and 0x0f, type shr 4, u16(b, o + 2) * 0.5, 50 - u16(b, o + 4) * 0.1)
    }

    /**
     * Float-свойства радара и камеры (`MPC_LANEEQUATIONC1` и др.) прошивка отдаёт целым числом шины CAN в битах float:
     * 2047 приходит как 2.868E-42. Настоящая величина такой не бывает, поэтому возвращаем целое; иначе null.
     */
    fun canRaw(v: Double): Int? =
        v.takeIf { it != 0.0 && Math.abs(it) < 1e-37 }?.let { java.lang.Float.floatToRawIntBits(it.toFloat()) }

    /** Датчики в комплектации: системное свойство `seres.platform.config.<имя>` → подпись. По ним решают и штатные «Настройки». */
    val SENSORS = linkedMapOf(
        "medium.range.radar" to "Радар впереди",
        "multi.purpose.camera" to "Камера впереди",
        "short.range.radar.one" to "Радары по углам"
    )

    /** Штатные «Настройки» считают датчик установленным только при 1. */
    fun installed(value: String?): String = when (value) {
        null, "" -> "неизвестно"
        "1" -> "есть"
        "0" -> "нет"
        else -> "код $value"
    }

    private fun property(text: String, name: String): String? =
        Regex("\\[seres\\.platform\\.config\\." + Regex.escape(name) + "]:\\s*\\[([^\\]]*)]").find(text)?.groupValues?.get(1)

    /** Те ли файлы приборки, по которым составлены таблицы: строки `openssl dgst -sha256`. */
    private fun hmi(text: String): String {
        val sha = Regex("\\((?:\\S*/)?([\\w.]+)\\)= *([0-9a-f]{64})").findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
        val other = HMI.filter { (n, h) -> sha[n] != h }.keys
        return when {
            HMI.keys.none(sha::containsKey) -> "не сверены"
            other.isEmpty() -> "те же, что разобраны"
            else -> "не совпали: ${other.joinToString()}"
        }
    }

    /** Расшифровка к файлу пакета логов: какие датчики есть, что на приборке, работает ли сторонний `fcwd`. */
    fun explain(text: String): String = buildString {
        append(SENSORS.entries.joinToString { (name, title) -> "$title: ${installed(property(text, name))}" }).append('\n')
        append("файлы приборки: ").append(hmi(text)).append('\n')
        val warn = bytes(text, WARN)
        append("приборка: ").append(AdasWarn.describe(warn?.let { u8(it, 0) })).append('\n')
        val scene = bytes(text, SCENE)
        append("цели: ").append(
            when {
                scene == null -> "нет данных"
                else -> targets(scene).joinToString("; ") { t ->
                    String.format(Locale.ROOT, "%c вид %d цвет %d, %.1f м, вбок %.1f м", t.slot, t.kind, t.color, t.aheadM, t.sideM)
                }.ifEmpty { "нет" }
            }
        ).append('\n')
        bytes(text, LAMPS)?.let {
            append("помеха двери: слева ${u8(it, 0)}, справа ${u8(it, 1)}; сзади ${u8(it, 2)}; ")
            append("поперёк спереди: слева ${u8(it, 3)}, справа ${u8(it, 4)}\n")
        }
        bytes(text, PARKING)?.let { b -> append("парктроник спереди, см: ").append((0 until 6).joinToString(" ") { "${u8(b, it)}" }).append('\n') }
        bytes(text, GAUGES)?.let { append("скорость на приборке: ${u16(it, 0)}\n") }
        val fcwd = Regex("(?m)^\\s*\\d+\\s.*\\bfcwd\\b").containsMatchIn(text)
        append("сторонний fcwd: ").append(if (fcwd) "запущен" else "не найден").append('\n')
    }
}
