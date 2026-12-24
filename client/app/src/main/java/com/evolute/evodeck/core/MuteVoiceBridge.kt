package com.evolute.evodeck.core

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.io.IOException

/**
 * «Заглушить голос ассистента» (`mute_voice`, docs/MUTE-VOICE.md) нативно:
 * AppOps `PLAY_AUDIO` пакета голосового ассистента в `ignore`. На Android 11 AudioFlinger
 * (OpPlayAudioMonitor) и PlayerBase приложения глушат все его дорожки (AudioTrack, SoundPool,
 * MediaPlayer) — громкость 0, приложение работает дальше. Выключение — вернуть режим,
 * сохранённый при включении (нет записи — `default`).
 *
 * Цель — только пакет с отдельным uid: AudioFlinger проверяет op у ВСЕХ пакетов uid, поэтому
 * `ignore` для `com.seres.settings` (uid 1000) заглушил бы весь системный uid (system_server,
 * multimediaservice, hvac, dialer…). Проверено 21.12.2026, см. документ.
 *
 * Фразы самих Настроек («не открывайте дверь», «включите свет») этот тумблер не трогает: предупреждение о машине
 * сзади отключается только отдельно, [CarVoiceBridge]. Наблюдатель `EvoVoiceMute` ([MuteVoicePlan.HELPER]) только
 * записывает, кто говорит.
 *
 * Состояние: `features/f_mute_voice` (пишет дашборд); AppOps переживает перезагрузку сам, помощник — нет.
 * После загрузки оба возвращает BootReceiver, дальше раз в 5 мин проверяет FeatureKeeper ([keep]).
 */
object MuteVoiceBridge {

    const val FEATURE_ID = "mute_voice"
    const val PREF_FILE = "features"
    const val PREF_KEY = "f_$FEATURE_ID"
    private const val PREV_PREFIX = "mute_voice_prev_"
    private const val LOG_MAX = 32 * 1024L
    /** Дашборд пишет тумблер после [set]: всё это время хранитель не должен поднять выключенное. */
    private const val SETTLE_MS = 60_000L

    @Volatile private var lastSetAt = 0L
    private var helperFails = 0
    private var helperRetryAt = 0L

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getBoolean(PREF_KEY, false)

    /**
     * Включить/выключить. [shell] — root-shell (вывод целиком). Ошибка AppOps — [IOException]; отказ помощника
     * тумблер не отменяет: ассистент заглушён, а причина видна в ответе и журнале.
     */
    @Synchronized
    fun set(ctx: Context, on: Boolean, shell: (String) -> String): String {
        val app = ctx.applicationContext
        lastSetAt = SystemClock.elapsedRealtime()
        try {
            val off = if (on) null else helper(app, false, shell)
            val msg = setAppOp(app, on, shell)
            val h = off ?: helper(app, true, shell)
            helperFails = if (h.ok) 0 else 1
            helperRetryAt = SystemClock.elapsedRealtime() + MuteVoicePlan.retryMs(helperFails)
            return "$msg; ${MuteVoicePlan.helperNote(on, h)}"
        } finally {
            lastSetAt = SystemClock.elapsedRealtime()
        }
    }

    /**
     * Проверка хранителя: вернуть сброшенный AppOps и упавшего помощника. null — всё на месте или тумблер только
     * что переключали; иначе — что сделано и удачно ли.
     */
    @Synchronized
    fun keep(ctx: Context, shell: (String) -> String): Pair<Boolean, String>? {
        val app = ctx.applicationContext
        val now = SystemClock.elapsedRealtime()
        if (!isEnabled(app) || (lastSetAt > 0L && now - lastSetAt < SETTLE_MS)) return null
        val done = ArrayList<String>()
        var ok = true
        val probe = MuteVoicePlan.parseProbe(shell(MuteVoicePlan.probeCommand(MuteVoicePlan.TARGET)), MuteVoicePlan.TARGET)
        if (MuteVoicePlan.targetProblem(probe) == null && probe.mode != MuteVoicePlan.MUTED) {
            runCatching { setAppOp(app, true, shell) }
                .onSuccess { done += "AppOps был ${probe.mode ?: "?"} — $it" }
                .onFailure { ok = false; done += "AppOps: ${it.message ?: it.javaClass.simpleName}" }
        }
        if (now >= helperRetryAt && !MuteVoicePlan.parseHelper(shell(MuteVoicePlan.helperCommand("check"))).ok) {
            val h = helper(app, true, shell)
            helperFails = if (h.ok) 0 else helperFails + 1
            helperRetryAt = SystemClock.elapsedRealtime() + MuteVoicePlan.retryMs(helperFails)
            ok = ok && h.ok
            done += MuteVoicePlan.helperNote(true, h)
        }
        return if (done.isEmpty()) null else ok to done.joinToString("; ")
    }

    private fun helper(app: Context, on: Boolean, shell: (String) -> String): MuteVoicePlan.HelperReply {
        val cmd = if (on) "on" else "off"
        val r = runCatching { MuteVoicePlan.parseHelper(shell(MuteVoicePlan.helperCommand(cmd))) }
            .getOrElse { MuteVoicePlan.HelperReply(false, it.message ?: it.javaClass.simpleName) }
        log(app, "$cmd: ${if (r.ok) "ok" else "FAIL"} ${MuteVoicePlan.HELPER} — ${r.detail}")
        return r
    }

    private fun setAppOp(app: Context, on: Boolean, shell: (String) -> String): String {
        val prefs = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        val pkg = MuteVoicePlan.TARGET
        val probe = MuteVoicePlan.parseProbe(shell(MuteVoicePlan.probeCommand(pkg)), pkg)
        val problem = MuteVoicePlan.targetProblem(probe)
        if (problem != null) {
            // Выключение при отсутствующем пакете — уже «как было», не ошибка.
            if (!on && probe.uid == null) {
                prefs.edit().remove(PREV_PREFIX + pkg).apply()
                return log(app, "off: $problem — нечего возвращать")
            }
            throw IOException(log(app, "${if (on) "on" else "off"}: $problem"))
        }
        val prevKey = PREV_PREFIX + pkg
        val target: String
        if (on) {
            // Исходный режим запоминаем один раз: при повторном включении (boot) там уже ignore.
            if (!prefs.contains(prevKey)) {
                prefs.edit().putString(prevKey, MuteVoicePlan.prevToStore(probe.mode)).apply()
            }
            target = MuteVoicePlan.MUTED
        } else {
            target = MuteVoicePlan.restoreMode(prefs.getString(prevKey, null))
        }
        val out = shell(MuteVoicePlan.setCommand(pkg, target))
        val got = MuteVoicePlan.parseGetMode(out)
        if (!MuteVoicePlan.confirmed(target, got)) {
            throw IOException(log(app, "${if (on) "on" else "off"}: режим не подтвердился " +
                "(нужен $target, сейчас ${got ?: "?"}): ${MuteVoicePlan.tail(out)}"))
        }
        if (!on) prefs.edit().remove(prevKey).apply()
        val msg = if (on) "голос ассистента заглушён ($pkg)" else "голос ассистента возвращён ($target)"
        log(app, "${if (on) "on" else "off"}: ok $pkg PLAY_AUDIO=$target")
        return msg
    }

    private fun log(ctx: Context, msg: String): String {
        runCatching {
            val f = File(ctx.filesDir, "mute-voice.log")
            if (f.length() > LOG_MAX) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
        return msg
    }
}

/** Чистая логика [MuteVoiceBridge] (JVM-тесты без Android). */
object MuteVoicePlan {

    /** Голосовой ассистент F515 (TTS ответов и озвучка уведомлений), uid 10028 на 21.12.2026. */
    const val TARGET = "com.huawei.voice.car"
    const val OP = "PLAY_AUDIO"
    /** AppOpsManager.OP_PLAY_AUDIO (Android 11). */
    const val OP_NUM = 28
    const val MUTED = "ignore"
    /** Первый uid приложений: ниже — системные общие uid (1000 и т.п.). */
    const val FIRST_APP_UID = 10_000

    /** Наблюдатель «кто говорит», `native/voice/EvoVoiceMute.java`: громкость не меняет. */
    const val HELPER = "evo-voice-apply.sh"

    data class HelperReply(val ok: Boolean, val detail: String)

    fun helperCommand(cmd: String): String {
        require(cmd in setOf("on", "off", "check"))
        return "sh /data/local/tmp/evodeck/apply/$HELPER $cmd 2>&1"
    }

    /** Итог — последняя строка `APPLY_*`; её нет (скрипт не разложен, срок вышел) — отказ. */
    fun parseHelper(out: String): HelperReply {
        val line = out.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("APPLY_") }
            ?: return HelperReply(false, tail(out).ifEmpty { "нет ответа" })
        return HelperReply(line.startsWith("APPLY_OK"), line.substringAfter(' ', "").take(160))
    }

    fun helperNote(on: Boolean, r: HelperReply): String = when {
        !on && r.ok -> "журнал речи остановлен"
        !on -> "журнал речи: ${r.detail}"
        r.ok -> "подсказки и предупреждения машины звучат"
        else -> "подсказки и предупреждения машины звучат; журнал речи не ведётся (${r.detail})"
    }

    /** Помощник не встаёт — пробуем всё реже: 5, 10, 20, 40, 60 минут. */
    fun retryMs(fails: Int): Long = if (fails <= 0) 0L else minOf(60L, 5L shl minOf(fails - 1, 4)) * 60_000L

    private val SAFE = Regex("""^[A-Za-z0-9_.]+$""")
    private val MODES = setOf("allow", "ignore", "deny", "default", "foreground")
    private const val OUT = "/data/local/tmp/evodeck-mute-voice.out"

    /**
     * uid пакета, число пакетов с этим uid и appops.xml-блок пакета. Всё — быстрые чтения
     * файлов: `appops get`/`pm` на F515 висят минутами.
     */
    fun probeCommand(pkg: String): String {
        require(SAFE.matches(pkg))
        return "U=\$(awk '\$1==\"$pkg\"{print \$2}' /data/system/packages.list); " +
            "echo \"MV_UID=\$U\"; " +
            "[ -n \"\$U\" ] && echo \"MV_SHARED=\$(awk -v u=\"\$U\" '\$2==u' /data/system/packages.list | wc -l)\"; " +
            "echo MV_XML_BEGIN; " +
            "sed -n '/<pkg n=\"$pkg\">/,/<\\/pkg>/p' /data/system/appops.xml 2>/dev/null; " +
            "echo MV_XML_END"
    }

    /**
     * `appops set` + `appops get` под `timeout`, вывод — через файл: `cmd appops` держит pipe
     * после KILL обёртки (`adb shell` без файла висит до конца команды, проверено 21.12.2026).
     */
    fun setCommand(pkg: String, mode: String): String {
        require(SAFE.matches(pkg) && mode in MODES)
        return "rm -f $OUT; ${BinderCmd.PROBE}" +
            "${BinderCmd.part("appops set $pkg $OP $mode")} </dev/null >/dev/null 2>&1; echo \"MV_SET_RC=\$?\"; " +
            "${BinderCmd.part("appops get $pkg $OP")} </dev/null >$OUT 2>&1; echo \"MV_GET_RC=\$?\"; " +
            "cat $OUT 2>/dev/null; rm -f $OUT"
    }

    data class Probe(val uid: Int?, val sharedCount: Int, val mode: String?)

    fun parseProbe(out: String, pkg: String): Probe {
        var uid: Int? = null
        var shared = 0
        val xml = StringBuilder()
        var inXml = false
        for (raw in out.lineSequence()) {
            val t = raw.trim()
            when {
                t == "MV_XML_BEGIN" -> inXml = true
                t == "MV_XML_END" -> inXml = false
                inXml -> xml.append(t).append('\n')
                t.startsWith("MV_UID=") -> uid = t.removePrefix("MV_UID=").toIntOrNull()
                t.startsWith("MV_SHARED=") -> shared = t.removePrefix("MV_SHARED=").trim().toIntOrNull() ?: 0
            }
        }
        return Probe(uid, shared, modeFromXml(xml.toString(), pkg))
    }

    /** Почему пакет нельзя глушить (null — можно). */
    fun targetProblem(p: Probe): String? = when {
        p.uid == null -> "пакет $TARGET не установлен"
        p.uid % 100_000 < FIRST_APP_UID -> "у $TARGET системный uid ${p.uid}: заглушится весь uid"
        p.sharedCount > 1 -> "uid ${p.uid} общий для ${p.sharedCount} пакетов: заглушатся все"
        else -> null
    }

    /**
     * Package-режим op [OP_NUM] из блока `<pkg n="pkg">` appops.xml. Нет op/атрибута m —
     * `default`; нет блока — null (режим не записан, тоже штатный).
     */
    fun modeFromXml(xml: String, pkg: String): String? {
        val s = xml.indexOf("<pkg n=\"$pkg\">")
        if (s < 0) return null
        val e = xml.indexOf("</pkg>", s).let { if (it < 0) xml.length else it }
        val block = xml.substring(s, e)
        val op = Regex("""<op\s+n="$OP_NUM"([^>]*)>""").find(block) ?: return "default"
        val m = Regex("""\bm="(\d+)"""").find(op.groupValues[1])?.groupValues?.get(1)?.toIntOrNull()
            ?: return "default"
        return when (m) {
            0 -> "allow"; 1 -> "ignore"; 2 -> "deny"; 4 -> "foreground"; else -> "default"
        }
    }

    /** Что сохранить как исходный режим (уже ignore/не прочитан — значит штатный default). */
    fun prevToStore(mode: String?): String =
        if (mode == null || mode == MUTED || mode !in MODES) "default" else mode

    /** Режим для выключения. */
    fun restoreMode(stored: String?): String = prevToStore(stored)

    /** Режим из вывода `appops get <pkg> PLAY_AUDIO`: `PLAY_AUDIO: ignore; time=…`. */
    fun parseGetMode(out: String): String? {
        val m = Regex("""^\s*$OP:\s*([a-z]+)""", RegexOption.MULTILINE).find(out) ?: run {
            // Без записи `appops get` печатает «No operations.» — это default.
            return if (out.contains("No operations")) "default" else null
        }
        return m.groupValues[1].takeIf { it in MODES }
    }

    /** Подтверждено ли. default без строки op — норма; allow для default тоже штатно. */
    fun confirmed(want: String, got: String?): Boolean = when (want) {
        "default" -> got == "default" || got == "allow"
        else -> got == want
    }

    fun tail(out: String): String =
        out.lines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(3).joinToString(" | ").take(200)
}
