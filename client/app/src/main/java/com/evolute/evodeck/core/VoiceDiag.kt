package com.evolute.evodeck.core

/**
 * Сводка «что глушит ассистента» по выводу [DeviceDiag.muteCmd]: первые строки `device-mute-*.txt` и журнала. Только разбор
 * текста, JVM-тесты — `VoiceDiagTest`. Чего в выводе нет, о том сказано «не прочитано»: пустой раздел — не «всё в порядке».
 */
object VoiceDiag {

    const val TITLE = "=== что глушит ассистента: сводка"

    private const val TOGGLE = "«Глушить голос штатного ассистента»"
    private const val KEEP = "«Не глушить выбранный ассистент»"

    /**
     * Что EvoDeck решил сделать с голосом ([MuteVoiceBridge.want]); задаёт EvoApplication. Из файлов это видно не всё: ассистента могли
     * выбрать и другой кнопкой руля. null — судим по файлам.
     */
    @Volatile
    var want: () -> MuteVoicePlan.Want? = { null }

    /** Разделы, без которых вывод неполон: имя в файле → как назвать человеку. */
    val SECTIONS = listOf(
        "toggles" to "тумблеры EvoDeck", "voice target" to "кнопка голоса", "voice settings" to "помощники системы",
        "appops PLAY_AUDIO" to "право на звук", "helpers" to "помощники EvoDeck", "hook maps" to "библиотеки в процессах",
        "audio focus" to "аудиофокус", "audio players" to "плееры", "audio streams" to "громкость потоков", "assistant events" to "звук ассистента"
    )

    /** Списка пакетов нет — «не установлен» утверждать нельзя. */
    const val NO_LIST = "packages.list не прочитан"
    private val MUTED = setOf("ignore", "deny")

    /**
     * Право на звук. [live] — ответ `appops get` ([liveUid] — режим всего uid), [saved]/[savedUid] — файл `appops.xml`: система
     * пишет его с опозданием. null — не прочитано.
     */
    data class Op(
        val pkg: String, val uid: Int?, val pid: String, val live: String?, val liveUid: String?, val saved: String?, val savedUid: String?, val note: String
    ) {
        val asked get() = live != null || liveUid != null
        /** Режим, который действует: у uid он важнее, живой ответ важнее файла. */
        val mode: String? get() =
            if (asked) liveUid?.takeIf { it in MUTED } ?: live ?: "default" else savedUid?.takeIf { it in MUTED } ?: saved
        val muted get() = mode in MUTED
    }

    data class Summary(val verdict: String, val lines: List<String>) {
        val text get() = (listOf("ВЫВОД: $verdict") + lines).joinToString("\n")
    }

    /** Раздел `=== name`; null — его нет. */
    internal fun section(raw: String, name: String): List<String>? {
        val lines = raw.lines()
        val i = lines.indexOfFirst { it.trim() == "=== $name" }
        return if (i < 0) null else lines.drop(i + 1).takeWhile { !it.startsWith("=== ") }.map { it.trim() }.filter { it.isNotEmpty() }
    }

    internal fun ops(raw: String): List<Op> = section(raw, "appops PLAY_AUDIO").orEmpty().mapNotNull { l ->
        val m = OP_LINE.find(l) ?: return@mapNotNull null
        val (pkg, uid, pid, saved, savedUid, rc, live) = m.destructured
        val uidMode = Regex("Uid mode: ${MuteVoicePlan.OP}: ([a-z]+)").find(live)?.groupValues?.get(1)
        val mode = Regex("(?<!Uid mode: )${MuteVoicePlan.OP}: ([a-z]+)").find(live)?.groupValues?.get(1)
            ?: "default".takeIf { "No operations" in live }
        Op(pkg, uid.toIntOrNull(), pid, mode, uidMode, savedMode(saved), savedMode(savedUid), if (mode == null && uidMode == null) "rc=$rc ${live.trim()}".trim() else "")
    }

    private val OP_LINE = Regex("^(\\S+) uid=(\\d*) pid=(\\S*) saved=\\[([^]]*)] saved_uid=\\[([^]]*)] rc=(\\S*) live=\\[(.*)]$")

    /** `op n="28" m="1"` → `ignore`; без `m` — default; пусто — записи нет. */
    private fun savedMode(op: String): String? =
        if (op.isBlank()) null else when (Regex("\\bm=\"(\\d+)\"").find(op)?.groupValues?.get(1)) {
            "0" -> "allow"; "1" -> "ignore"; "2" -> "deny"; "4" -> "foreground"; else -> "default"
        }

    private fun pref(lines: List<String>?, key: String): String? = lines?.firstNotNullOfOrNull { l ->
        if ("name=\"$key\"" !in l) null
        else Regex("value=\"([^\"]*)\"").find(l)?.groupValues?.get(1) ?: Regex(">([^<]*)</").find(l)?.groupValues?.get(1)
    }

    fun summary(raw: String, decided: MuteVoicePlan.Want? = null): Summary {
        val toggles = section(raw, "toggles")
        val muteOn = pref(toggles, MuteVoiceBridge.PREF_KEY)
        // Как в [MuteVoiceBridge]: нет записи — включён; получателя не сохраняли — не выбирали.
        val keep = pref(toggles, MuteVoiceBridge.KEEP_KEY) != "false"
        val onButton = pref(section(raw, "voice target"), "voice_target") == "system"
        val want = decided ?: if (toggles == null) null else MuteVoicePlan.want(muteOn == "true", keep, onButton)
        val ops = ops(raw)
        val opsRead = section(raw, "appops PLAY_AUDIO")?.none { it == NO_LIST } == true
        val me = ops.firstOrNull { it.pkg == MuteVoicePlan.TARGET }
        val players = section(raw, "audio players")
        val streams = section(raw, "audio streams")
        val events = section(raw, "assistant events")
        val mine = players.orEmpty().filter { me?.uid != null && "u/pid:${me.uid}/" in it }
        val now = mine.filter { "state:started" in it }
        val piids = mine.mapNotNull { Regex("piid:(\\d+)").find(it)?.groupValues?.get(1) }.toSet()
        val mutedPlayers = players.orEmpty().filter { it.startsWith("muted player piids:") }
            .flatMap { it.substringAfter(':').trim().split(' ') }.filter { it in piids }
        val ducked = players.orEmpty().any { me?.uid != null && Regex("^uid:\\s?${me.uid}\\b").containsMatchIn(it) }
        val speech = events.orEmpty().filter { " new player " in it && "USAGE_ASSISTANT " in it }
        val libs = section(raw, "hook maps")
        val foreign = libs.orEmpty().filter { it.startsWith("${MuteVoicePlan.TARGET} ") && "/data/local/tmp/" in it }
        val quiet = streams.orEmpty().filter { " muted=true" in it }.map { it.substringBefore(' ') }

        val why = ArrayList<String>()
        when {
            !opsRead || (me != null && me.mode == null && !me.asked && me.note.isNotEmpty()) -> Unit
            me == null -> why += "ассистент ${MuteVoicePlan.TARGET} не установлен"
            me.muted && want == MuteVoicePlan.Want.MUTE ->
                why += "заглушил EvoDeck — включён тумблер $TOGGLE (${MuteVoicePlan.OP}=${me.mode})" +
                    if (onButton && !keep) ". Ассистент выбран на руле, но $KEEP выключен" else ""
            me.muted && want == MuteVoicePlan.Want.CHOSEN ->
                why += "ассистент выбран на руле и должен звучать, но запрет EvoDeck (${MuteVoicePlan.OP}=${me.mode}) ещё не снят: вернёт сам за несколько минут"
            me.muted -> why += "звук запрещён (${MuteVoicePlan.OP}=${me.mode}), но тумблер EvoDeck " +
                when {
                    want == null -> "не прочитан"
                    // Те же признаки, что у [VoiceMutePlan.leftovers].
                    "mute_voice_prev_${MuteVoicePlan.TARGET}" in raw || "\nvoice-mute.on=on" in raw ->
                        "выключен: осталось после EvoDeck, он вернёт звук сам за несколько минут"
                    else -> "выключен и ставил не EvoDeck: включить и выключить тумблер — вернётся"
                }
        }
        if (mutedPlayers.isNotEmpty()) why += "система заглушила плеер ассистента (piid ${mutedPlayers.joinToString()}): обычно это звонок"
        if (me != null && me.pid.isEmpty()) why += "процесс ассистента не запущен"

        val maybe = ArrayList<String>()
        if (quiet.isNotEmpty()) maybe += "заглушены потоки ${quiet.joinToString()}"
        if (ducked) maybe += "плеер ассистента приглушён из-за чужого звука"
        if (foreign.isNotEmpty()) maybe += "в процессе ассистента посторонняя библиотека"
        if (events != null && speech.isEmpty() && now.isEmpty() && me != null) maybe += "в последних событиях он и не начинал говорить"

        val verdict = when {
            why.isNotEmpty() -> why.joinToString("; ")
            !opsRead || me?.mode == null && me?.asked != true && me?.note?.isNotEmpty() == true -> "право на звук не прочитано, причина не ясна"
            want == MuteVoicePlan.Want.MUTE -> "тумблер $TOGGLE включён, но запрета на звук нет — ассистент слышен"
            maybe.isNotEmpty() -> "запрета на звук нет; возможно: ${maybe.joinToString("; ")}"
            else -> "причины не видно: запрета на звук нет, плееры и потоки не заглушены"
        }

        val out = ArrayList<String>()
        out += "тумблер $TOGGLE: ${onOff(toggles, muteOn)}; $KEEP: ${onOff(toggles, keep.toString())}"
        if (want != null) out += "решение EvoDeck: ${MuteVoicePlan.describe(want)}"
        if (me != null) out += "${MuteVoicePlan.OP} у ассистента: ${opText(me)}; pid ${me.pid.ifEmpty { "нет" }}"
        val rest = ops.filter { it !== me }
        rest.filter { it.muted }.forEach { out += "ЕЩЁ ЗАГЛУШЁН: ${it.pkg} — ${opText(it)}" }
        rest.filter { !it.muted && it.mode != null }.takeIf { it.isNotEmpty() }?.let { l -> out += "звук разрешён: ${l.joinToString { it.pkg }}" }
        rest.filter { it.mode == null && it.note.isNotEmpty() }.forEach { out += "${it.pkg}: право не прочитано (${it.note.take(80)})" }
        if (events != null && me != null) out += "ассистент начинал говорить: " +
            (if (speech.isEmpty()) "нет в последних событиях" else "${speech.size} раз, последний — ${speech.last().split(' ').take(2).joinToString(" ")}") +
            "; сейчас играет: ${if (now.isEmpty()) "нет" else "да"}"
        if (maybe.isNotEmpty() && why.isNotEmpty()) out += "кроме того: ${maybe.joinToString("; ")}"
        section(raw, "audio focus")?.lastOrNull { "pack:" in it }?.let { l ->
            fun f(k: String) = Regex("$k: (\\S+)").find(l)?.groupValues?.get(1) ?: "?"
            out += "аудиофокус сейчас: ${f("pack")} (${f("gain")}, потеря ${f("loss")})"
        }
        section(raw, "voice target")?.let { t ->
            val target = pref(t, "voice_target") ?: "system"
            out += "кнопка голоса (231): " + when (target) {
                "system" -> "штатный ассистент"
                "navi" -> "Алиса в Яндекс Навигаторе"
                "alice" -> "приложение Алисы"
                "custom" -> "приложение ${pref(t, "voice_package").orEmpty().ifEmpty { "не выбрано" }}"
                else -> target
            }
        }
        section(raw, "voice settings")?.let { s ->
            out += "помощники системы: " + s.joinToString { l -> "${Regex("name=\"([^\"]*)\"").find(l)?.groupValues?.get(1)}=${pref(listOf(l), "").orEmpty().ifEmpty { value(l) }}" }
                .ifEmpty { "не заданы" }
        }
        val phrases = pref(toggles, CarVoiceBridge.PREF_KEY)
        out += "тумблер «Глушить только подсказки машины» (ассистента не касается): ${onOff(toggles, phrases)}" +
            (if (phrases == "true") ", ${asked(toggles)}" else "")
        out += silentPhrases(raw)
        section(raw, "car voice suppressed")?.takeIf { it.isNotEmpty() }?.let { l -> out += "не прозвучало из-за глушения, последнее: ${l.takeLast(5).joinToString("; ") { suppressed(it) }}" }
        libs?.filter { "/data/local/tmp/" in it }?.forEach { out += "библиотеки: $it" }
        val absent = SECTIONS.filter { section(raw, it.first) == null }.map { it.second }
        if (absent.isNotEmpty()) out += "НЕ СОБРАНО: ${absent.joinToString()}"
        if (NO_LIST in raw) out += "НЕ СОБРАНО: $NO_LIST"
        // Коду мгновенно ответившей команды не верим: `timeout` из toybox иногда отдаёт за неё 127. Пусто или убита по сроку — не собрано.
        raw.lines().firstOrNull { AUDIO_LOST.containsMatchIn(it) }?.let { out += "НЕ СОБРАНО: $it" }
        return Summary(verdict, out)
    }

    /** Чему велено молчать — как в [CarVoiceBridge.selected]: предупреждение безопасности только подтверждённое. */
    private fun asked(toggles: List<String>?): String {
        val saved = CarVoicePlan.selection(pref(toggles, CarVoiceBridge.KEY_ITEMS))
        val on = CarVoicePlan.allowed(saved, CarVoicePlan.parse(pref(toggles, CarVoiceBridge.KEY_SAFETY_OK).orEmpty()))
        val waiting = saved - on
        return "велено молчать: ${on.size}, из них предупреждений безопасности ${CarVoicePlan.safety(on).size}" +
            if (waiting.isEmpty()) "" else "; отмечены без подтверждения и звучат: ${CarVoicePlan.format(waiting)}"
    }

    /** Что из фраз машины молчит на самом деле: ответ хука и живой `evo-avmvoice`, а не список в настройках. */
    internal fun silentPhrases(raw: String): String {
        val head = "фразы машины молчат на самом деле"
        val helpers = section(raw, "helpers")
        val maps = section(raw, "hook maps")
        if (helpers == null || maps == null) return "$head: не прочитано"
        fun v(key: String) = helpers.firstOrNull { it.startsWith("$key=") }?.substringAfter('=').orEmpty()
        val loaded = maps.any { it.startsWith("${VoiceMutePlan.SETTINGS} ") && "evo-carvoicehook" in it }
        val alive = v("carvoice.alive")
        val set = if (loaded) VoiceMutePlan.hookSet(alive, v("uptime").substringBefore('.').toLongOrNull()) else "0"
        val avm = helpers.any { it.startsWith("${CarVoicePlan.AVM_SCRIPT}: APPLY_OK") && " alive " in it }
        val items = set?.let { CarVoicePlan.parse(it) - VoiceMutePlan.hookMiss(alive) }.orEmpty() + if (avm) setOf(CarVoicePlan.AVM) else emptySet()
        val unknown = if (set == null) "про фразы Настроек неизвестно: хук загружен, но не отвечает" else ""
        return "$head: " + listOf(unknown, if (items.isEmpty()) "" else CarVoicePlan.count(items)).filter { it.isNotEmpty() }.joinToString("; ").ifEmpty { "ни одна" }
    }

    /** «12-27 10:11:02.100 4109 ADS_SPEAK_BEWARE_BEHIND — подавлено» → с русским названием. */
    private fun suppressed(line: String): String {
        val w = line.split(' ')
        return if (w.size > 2 && w[0][0].isDigit() && w[2] in CarVoicePlan.ALL) "${w[0]} ${w[1].substringBefore('.')} ${CarVoicePlan.name(w[2])}" else line.removeSuffix(" — подавлено").replace("MUTE ${VoiceMutePlan.AVM_HOST}", "автопарковка")
    }

    private val AUDIO_LOST = Regex("^dumpsys audio rc=(?:(?:124|137) |\\d* size=0$)")

    private fun value(l: String) = Regex("value=\"([^\"]*)\"").find(l)?.groupValues?.get(1).orEmpty().ifEmpty { "пусто" }

    private fun onOff(read: List<String>?, v: String?) = when {
        read == null -> "не прочитан"
        v == "true" -> "ВКЛЮЧЁН"
        else -> "выключен"
    }

    private fun opText(o: Op): String {
        val live = when {
            o.liveUid != null && o.liveUid in MUTED -> "${o.liveUid} (весь uid)"
            o.live != null -> o.live
            o.liveUid != null -> o.liveUid
            else -> "не ответил (${o.note.take(80)})"
        }
        val saved = o.savedUid?.takeIf { it in MUTED } ?: o.saved ?: "записи нет"
        return "сейчас $live, в файле $saved"
    }

    /** Сводка перед сырым выводом; главная строка — и в журнал EvoDeck. */
    fun report(raw: String): String = runCatching {
        val s = summary(raw, runCatching { want() }.getOrNull())
        Journal.line("Диагностика звука: ${s.verdict}")
        Journal.line("Диагностика звука: ${silentPhrases(raw)}")
        "$TITLE\n${s.text}\n"
    }.getOrElse { "$TITLE\n(не разобрано: ${it.javaClass.simpleName})\n" }
}
