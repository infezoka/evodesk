package com.evolute.evodeck.core.modem

/** Тип модема для автоопределения или ручного выбора. */
enum class ModemType(val key: String, val label: String) {
    AUTO("auto", "Авто"),
    NET("net", "Сетевой"),
    NCM("ncm", "NCM"),
    RNDIS("rndis", "RNDIS"),
    PPP("ppp", "PPP"),
    QMI("qmi", "QMI"),
    MBIM("mbim", "MBIM");

    companion object {
        fun fromKey(raw: String?): ModemType =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

enum class ApnMode(val key: String, val label: String) {
    AUTO("auto", "Автоматически"),
    MANUAL("manual", "Вручную");

    companion object {
        fun fromKey(raw: String?): ApnMode =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

/** Общие (не профильные) настройки USB-модема. Выключатель хранится в prefs features как f_modem. */
data class ModemSettings(
    val enabled: Boolean = false,
    val apnMode: ApnMode = ApnMode.AUTO,
    val apn: String = "",
    val user: String = "",
    val pass: String = "",
    val dial: String = "*99#",
    val type: ModemType = ModemType.AUTO
) {
    /** Значения, попадающие в конфиг-файл, не должны ломать построчный формат. */
    fun sanitized(): ModemSettings = copy(
        apn = clean(apn).take(120),
        user = line(user).take(120),
        pass = line(pass).take(120),
        dial = clean(dial).take(40).ifEmpty { "*99#" }
    )

    private fun line(s: String) = s.replace("\r", "").replace("\n", "")

    private fun clean(s: String) = line(s).replace("\"", "").replace("\\", "").trim()
}

data class ModemState(
    val enabled: Boolean = false,
    val present: Boolean = false,
    val stage: String = "",
    val iface: String = "",
    val ip: String = "",
    val gw: String = "",
    val dns: String = "",
    val operator: String = "",
    val netType: String = "",
    val bars: Int = 0,
    val registered: Boolean = false,
    val hasSim: Boolean = true,
    val mode: String = "",
    val modemKey: String = "",
    val modemModel: String = "",
    val error: String = "",
    val updated: Long = 0L
) {
    /** Значок показывается только при включённой функции и подключённом модеме. */
    val showIcon: Boolean get() = enabled && present

    /** Модем есть, но SIM/регистрации нет: палки пустые/перечёркнутые, тип сети не показываем. */
    val noService: Boolean get() = present && (!hasSim || !registered)

    val typeText: String get() = if (noService) "" else netType

    /** Краткий статус для карточки/экрана. */
    fun statusText(): String = when {
        !enabled -> "выкл"
        !present -> error.ifEmpty { if (stage.isNotEmpty() && stage != "idle" && stage != "disabled") "поиск модема" else "модем не найден" }
        !hasSim -> error.ifEmpty { "нет SIM" }
        !registered -> error.ifEmpty { "нет сети" }
        error.isNotEmpty() -> error
        ip.isNotEmpty() -> buildString {
            append("подключено")
            if (typeText.isNotEmpty()) append(": ").append(typeText)
            append(", ").append(bars).append("/5")
        }
        else -> stageLabel(stage).ifEmpty { "подключение" }
    }

    fun stageLabel(raw: String): String = when (raw.trim().lowercase()) {
        "disabled" -> "выкл"
        "idle" -> ""
        "search" -> "поиск модема"
        "modules" -> "загрузка модулей"
        "at-port" -> "поиск AT-порта"
        "sim" -> "проверка SIM"
        "registration" -> "регистрация в сети"
        "dhcp" -> "получение адреса"
        "check" -> "проверка интернета"
        "dial" -> "дозвон"
        "ppp" -> "PPP"
        "qmi" -> "QMI"
        "mbim" -> "MBIM"
        "modeswitch", "boot" -> "переключение режима"
        "connected" -> "подключено"
        else -> raw
    }

    fun details(): String = buildList {
        if (iface.isNotEmpty()) add("интерфейс: $iface")
        if (ip.isNotEmpty()) add("IP: $ip")
        if (gw.isNotEmpty()) add("шлюз: $gw")
        if (dns.isNotEmpty()) add("DNS: $dns")
        if (operator.isNotEmpty()) add("оператор: $operator")
        if (typeText.isNotEmpty()) add("сеть: $typeText")
        if (present) add("сигнал: $bars/5")
        stageLabel(stage).takeIf { it.isNotEmpty() }?.let { add("этап: $it") }
        if (error.isNotEmpty()) add("ошибка: $error")
    }.joinToString(" · ").ifEmpty { "нет данных" }
}

/** Разбор состояния из tmpfs-файла `key=value` и AT-ответов (чистые функции для JVM-тестов). */
object ModemStateParser {

    fun parse(text: String): ModemState {
        val map = HashMap<String, String>()
        for (raw in text.lineSequence()) {
            val line = raw.trim().trimEnd('\r')
            if (line.isEmpty() || line.startsWith("#")) continue
            val at = line.indexOf('=')
            if (at <= 0) continue
            map[line.substring(0, at).trim().lowercase()] = line.substring(at + 1).trim()
        }
        fun b(key: String, def: Boolean = false) = when (map[key]?.lowercase()) {
            "1", "true", "yes", "on" -> true
            "0", "false", "no", "off" -> false
            else -> def
        }
        return ModemState(
            enabled = b("enabled"),
            present = b("present"),
            stage = map["stage"].orEmpty(),
            iface = map["iface"].orEmpty(),
            ip = map["ip"].orEmpty(),
            gw = map["gw"].orEmpty(),
            dns = map["dns"].orEmpty(),
            operator = map["operator"].orEmpty(),
            netType = normalizeNetType(map["nettype"] ?: map["net_type"]),
            bars = (map["bars"]?.toIntOrNull() ?: 0).coerceIn(0, 5),
            registered = b("registered"),
            hasSim = b("sim", true),
            mode = map["mode"].orEmpty(),
            modemKey = map["modem_key"].orEmpty(),
            modemModel = map["modem_model"].orEmpty(),
            error = map["error"].orEmpty(),
            updated = map["updated"]?.toLongOrNull() ?: 0L
        )
    }

    fun normalizeNetType(raw: String?): String {
        val s = raw?.trim()?.uppercase().orEmpty()
        if (s.isEmpty()) return ""
        val token5g = Regex("(^|[^A-Z0-9])(NR|5G)([^A-Z0-9]|$)").containsMatchIn(s)
        return when {
            s.contains("LTE") || s.contains("4G") || s.contains("E-UTRAN") -> "LTE"
            token5g -> "5G"
            s.contains("3G") || s.contains("UMTS") || s.contains("HSPA") || s.contains("UTRAN") -> "3G"
            s.contains("2G") || s.contains("GSM") || s.contains("GPRS") || s.contains("EDGE") || s.contains("GERAN") -> "2G"
            else -> s.take(8)
        }
    }

    /** +CSQ rssi (0..31, 99 = неизвестно) -> 0..5 палок. */
    fun barsFromCsq(rssi: Int?): Int = when {
        rssi == null || rssi == 99 || rssi < 0 -> 0
        rssi <= 1 -> 0
        rssi <= 9 -> 1
        rssi <= 14 -> 2
        rssi <= 19 -> 3
        rssi <= 24 -> 4
        else -> 5
    }

    /** RSSI/RSRP (dBm) для сетевых модемов/Web API -> 0..5. */
    fun barsFromDbm(dbm: Int?): Int = when {
        dbm == null -> 0
        dbm >= -65 -> 5
        dbm >= -75 -> 4
        dbm >= -85 -> 3
        dbm >= -95 -> 2
        dbm >= -105 -> 1
        else -> 0
    }

    /** Значение из `+CSQ: 23,99`. */
    fun parseCsq(raw: String): Int? =
        Regex("""\+CSQ:\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let(::barsFromCsq)

    /** Зарегистрирован ли модем: +CREG/+CGREG/+CEREG со stat 1 или 5 (в т.ч. форма без n). */
    fun parseRegistered(raw: String): Boolean =
        Regex("""\+C(?:E|G)?REG:\s*(?:\d+\s*,\s*)?(\d+)""").findAll(raw).any { it.groupValues[1] == "1" || it.groupValues[1] == "5" }

    fun parseSimReady(raw: String): Boolean {
        val upper = raw.uppercase()
        if (upper.contains("ERROR") || upper.contains("SIM PIN") || upper.contains("NOT READY")) return false
        return Regex("""\+CPIN:\s*READY\b""").containsMatchIn(upper)
    }

    /** Тип сети из `+COPS: 0,0,"MTS",7` (AcT) или строки Web API. */
    fun parseCops(raw: String): String {
        val act = Regex("""\+COPS:\s*\d+,\d+,"[^"]*",\s*(\d+)""").find(raw)?.groupValues?.get(1)?.toIntOrNull()
        return actToNetwork(act)
    }

    fun actToNetwork(act: Int?): String = when (act) {
        0, 1 -> "2G"
        2, 3, 4, 5, 6 -> "3G"
        7, 8, 9, 10, 11, 12 -> "LTE"
        13, 14, 15 -> "5G"
        else -> ""
    }

    /** Оператор из `+COPS: 0,0,"MTS RUS",7`. */
    fun parseOperator(raw: String): String =
        Regex("\\+COPS:\\s*\\d+,\\d+,\"([^\"]*)\"").find(raw)?.groupValues?.get(1)?.trim().orEmpty()
}

/** Кодирование/разбор SMS и USSD (UCS2 hex и AT-текстовый режим). */
object ModemAtCodec {

    fun toUcs2Hex(s: String): String {
        val bytes = s.toByteArray(Charsets.UTF_16BE)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append("%02X".format(b.toInt() and 0xFF))
        return sb.toString()
    }

    fun fromUcs2Hex(hex: String): String {
        val h = hex.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        if (h.length < 4 || h.length % 4 != 0) return ""
        val bytes = ByteArray(h.length / 2) { i -> h.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return String(bytes, Charsets.UTF_16BE)
    }

    /** Текст из кавычек; ucs2=true — поле гарантированно UCS2-hex (AT CSCS="UCS2"). */
    fun decodeQuoted(raw: String, ucs2: Boolean = false): String =
        decodeText(raw.trim().trim('"'), ucs2)

    /** Тело SMS: без снятия кавычек, чтобы текст в кавычках не терял их. */
    private fun decodeText(s: String, ucs2: Boolean = false): String {
        if (s.isEmpty()) return ""
        val looksHex = s.length >= 4 && s.length % 4 == 0 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (!ucs2 || !looksHex) return s
        val decoded = fromUcs2Hex(s)
        if (decoded.isEmpty()) return s
        if (validUnicode(decoded) && decoded != s) return decoded
        return s
    }

    private fun validUnicode(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return false
                i += 2
                continue
            }
            if (c.isLowSurrogate()) return false
            if (c.isISOControl() && c != '\n' && c != '\r' && c != '\t') return false
            i++
        }
        return true
    }

    /**
     * Разбор `AT+CMGL="ALL"` в UCS2-режиме. Формат:
     * `+CMGL: 1,"REC UNREAD","002B...","","26/01/01,12:00:00+12"` затем строка hex-текста.
     * Возвращает входящие сообщения; индексы — как их вернул модем.
     */
    fun parseSmsList(raw: String): List<ModemSmsMessage> {
        val lines = raw.replace("\r", "").lines()
        val out = ArrayList<ModemSmsMessage>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.startsWith("+CMGL:")) {
                val parts = splitCsv(line.substringAfter(':').trim())
                val index = parts.getOrNull(0)?.trim()?.toIntOrNull() ?: -1
                val stat = parts.getOrNull(1)?.trim()?.trim('"').orEmpty()
                val sender = decodeQuoted(parts.getOrNull(2).orEmpty(), true)
                val date = parts.getOrNull(4)?.trim()?.trim('"').orEmpty()
                val body = buildString {
                    var j = i + 1
                    while (j < lines.size && !lines[j].trim().startsWith("+CMGL:") && !lines[j].trim().startsWith("OK") && !lines[j].trim().startsWith("ERROR")) {
                        append(lines[j].trim())
                        j++
                    }
                    i = j - 1
                }
                val text = decodeBody(body, true)
                out += ModemSmsMessage(
                    index = index,
                    sender = sender,
                    date = date,
                    text = text,
                    incoming = true,
                    status = stat
                )
            }
            i++
        }
        return out
    }

    private fun decodeBody(body: String, ucs2: Boolean): String = decodeText(body.trim(), ucs2)

    private fun splitCsv(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quoted = false
        for (c in s) {
            when {
                c == '"' -> { quoted = !quoted; cur.append(c) }
                c == ',' && !quoted -> { out += cur.toString(); cur.clear() }
                else -> cur.append(c)
            }
        }
        out += cur.toString()
        return out
    }

    /** Ответ USSD: `+CUSD: 0,"..."[,15]` -> текст; ошибка/нет ответа -> null. */
    fun parseUssd(raw: String): String? {
        val m = Regex("\\+CUSD:\\s*(\\d+)\\s*,\\s*\"([^\"]*)\"", RegexOption.DOT_MATCHES_ALL).find(raw) ?: return null
        if (m.groupValues[1] != "0") return null
        return decodeQuoted(m.groupValues[2], true)
    }

    /** Простой разбор XML ответа HiLink SMS (телефон/содержимое/дата). */
    fun parseHilinkSms(xml: String): List<ModemSmsMessage> {
        val out = ArrayList<ModemSmsMessage>()
        val rx = Regex("""<Message>(.*?)</Message>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
        for (m in rx.findAll(xml)) {
            val b = m.groupValues[1]
            fun tag(name: String): String =
                Regex("""<$name>\s*(?:<!\[CDATA\[)?(.*?)(?:\]\]>)?\s*</$name>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                    .find(b)?.groupValues?.get(1)?.trim().orEmpty()
            val cdata = Regex("<Content>\\s*<!\\[CDATA\\[(.*?)\\]\\]>\\s*</Content>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                .find(b)?.groupValues?.get(1)
            val content = cdata ?: unescapeXml(tag("Content"))
            out += ModemSmsMessage(
                index = tag("Index").toIntOrNull() ?: -1,
                sender = tag("Phone"),
                date = tag("Date"),
                text = content,
                incoming = true,
                status = if (tag("Read") == "1") "read" else "unread"
            )
        }
        return out
    }

    private fun unescapeXml(s: String): String = s
        .replace("&#10;", "\n").replace("&#13;", "")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
}

/** Сообщение SMS для UI/истории. */
data class ModemSmsMessage(
    val index: Int = -1,
    val sender: String = "",
    val date: String = "",
    val text: String = "",
    val incoming: Boolean = true,
    val status: String = ""
)
