package com.evolute.evodeck.core

import android.content.Context
import android.os.SystemClock

/**
 * Что на машине на самом деле заглушено и не осталось ли глушителя после выключенного тумблера (docs/MUTE-VOICE.md).
 *
 * Следы переживают и EvoDeck, и перезагрузку: `PLAY_AUDIO=ignore` лежит в `appops.xml`, помощники — отдельные процессы, хук сидит в
 * Настройках. Оборвался ADB посреди выключения, EvoDeck переустановили или питание пропало раньше, чем система записала AppOps, — тумблер
 * выключен, а звука нет. Хранитель включённые тумблеры проверял, выключенные — нет.
 *
 * Состояние снимает одна команда, только чтение файлов. Возвращаем лишь то, что ставил сам EvoDeck: чужой `ignore` называем и не трогаем.
 */
object VoiceMutes {

    private const val CHECK_MS = 5 * 60_000L
    /** Дольше SETTLE_MS мостов и записи AppOps на диск (до 10 с): проверка видит уже итог. */
    private const val AFTER_SET_MS = 65_000L
    private const val NEVER = Long.MAX_VALUE

    /** 0 — проверить при первой возможности: так начинается каждый процесс, в том числе после перезагрузки. */
    @Volatile private var nextAt = 0L
    private var fails = 0
    private var logged = ""

    /** Часы мостов и проверки; в тестах — свои. */
    internal var now: () -> Long = { SystemClock.elapsedRealtime() }

    /** Новый процесс EvoDeck: в памяти ничего нет, настройки и машина те же. */
    internal fun resetForTest() {
        nextAt = 0L
        fails = 0
        logged = ""
        MuteVoiceBridge.resetForTest()
        CarVoiceBridge.resetForTest()
    }

    /** Тумблер или список переключали: проверить итог, когда всё уляжется. */
    fun touch() {
        nextAt = now() + AFTER_SET_MS
    }

    /** Шаг хранителя. null — возвращать нечего; иначе что возвращено и удачно ли. */
    @Synchronized
    fun keep(ctx: Context, shell: (String) -> String): Pair<Boolean, String>? {
        val app = ctx.applicationContext
        val due = nextAt
        if (now() < due) return null
        val s = VoiceMutePlan.parse(shell(VoiceMutePlan.readCommand())) ?: return null
        val want = MuteVoiceBridge.want(app)
        // «Выбран на руле» — тоже «не глушить», но журнал речи при включённом тумблере ведётся.
        val assistantOn = want == MuteVoicePlan.Want.MUTE
        val enabled = want != MuteVoicePlan.Want.OFF
        val items = if (CarVoiceBridge.isEnabled(app)) CarVoiceBridge.selected(app) else emptySet()
        val owes = MuteVoiceBridge.owes(app)
        val text = VoiceMutePlan.describe(s, assistantOn, items, owes) + if (want == MuteVoicePlan.Want.CHOSEN) "; ${MuteVoicePlan.describe(want)}" else ""
        if (text != logged) {
            logged = text
            Journal.line("Глушители: $text")
        }
        val left = VoiceMutePlan.leftovers(s, assistantOn, items, owes, observerOn = enabled)
        if (left.isEmpty()) {
            fails = 0
            if (!assistantOn && owes) MuteVoiceBridge.settled(app)
            plan(due, if (enabled || items.isNotEmpty()) now() + CHECK_MS else NEVER)
            return null
        }
        val done = listOfNotNull(MuteVoiceBridge.release(app, left, shell), CarVoiceBridge.release(app, left, shell))
        val ok = done.isNotEmpty() && done.all { it.first }
        fails = if (ok) 0 else fails + 1
        // И после удачи — ещё одна проверка: AppOps на диске меняется не сразу.
        plan(due, now() + maxOf(AFTER_SET_MS, MuteVoicePlan.retryMs(fails)))
        return if (done.isEmpty()) null else ok to done.joinToString("; ") { it.second }
    }

    /** [touch] во время проверки важнее её собственного расписания. */
    private fun plan(due: Long, at: Long) {
        if (nextAt == due) nextAt = at
    }
}

/** Чистая логика [VoiceMutes] (JVM-тесты без Android). */
object VoiceMutePlan {

    const val SETTINGS = "com.seres.settings"
    const val AVM_HOST = "com.seres.avm"
    private const val BASE = "/data/local/tmp/evodeck"
    private const val HOOK = "evo-carvoicehook64"
    /** Хук пишет строку раз в секунду; старше — молчит (как в evo-carvoice-apply.sh). */
    private const val HOOK_FRESH_S = 10L

    enum class Left {
        /** AppOps ассистента. */
        ASSISTANT,
        /** `evo-voice`: сам не глушит, но при выключенном тумблере не нужен. */
        OBSERVER,
        /** Хук фраз в Настройках. */
        HOOK,
        /** `evo-avmvoice`: громкость автопарковки. */
        AVM
    }

    /**
     * [hookSet] — набор, который хук применяет сейчас: `0` — ничего, null — хук загружен, но молчит. [flagHook] — набор, который он должен
     * взять (файл переживает перезагрузку, хук — нет).
     */
    data class State(
        val assistant: MuteVoicePlan.Probe,
        val flagVoice: String = "",
        val voicePids: List<Int> = emptyList(),
        val settingsPid: Int? = null,
        val hookLoaded: Boolean = false,
        val hookSet: String? = "0",
        val flagHook: String = "",
        val avmUid: Int? = null,
        val flagAvm: String = "",
        val avmPids: List<Int> = emptyList(),
        /** Пункты набора, которых хук в этой сборке Настроек не нашёл: они звучат. */
        val hookMiss: Set<String> = emptySet()
    )

    fun readCommand(): String =
        MuteVoicePlan.probeCommand(MuteVoicePlan.TARGET) + "; " +
            "for f in voice-mute car-voice avm-voice; do echo \"VM_F_\$f=\$(cat $BASE/run/\$f.on 2>/dev/null)\"; done; " +
            // Командную строку запуска (в ней есть CLASSPATH=) за помощника не считаем, как и apply-скрипты.
            "for w in VoiceMute AvmMute; do L=; for p in \$(pgrep -f \"[E]vo\$w run\" 2>/dev/null); do " +
            "case \"\$(cat /proc/\$p/cmdline 2>/dev/null | tr '\\000' ' ')\" in *CLASSPATH=*) ;; *\"Evo\$w run\"*) L=\"\$L \$p\" ;; esac; done; " +
            "echo \"VM_P_\$w=\$L\"; done; " +
            "S=\$(pidof $SETTINGS 2>/dev/null); S=\${S%% *}; echo \"VM_S=\$S\"; " +
            "[ -n \"\$S\" ] && echo \"VM_L=\$(grep -c $HOOK /proc/\$S/maps 2>/dev/null)\"; " +
            "echo \"VM_K=\$(cat /dev/evodeck/carvoice.alive 2>/dev/null)\"; echo \"VM_T=\$(cat /proc/uptime 2>/dev/null)\"; " +
            "echo \"VM_A=\$(awk '\$1==\"$AVM_HOST\"{print \$2}' /data/system/packages.list 2>/dev/null)\"; echo VM_END"

    /** null — ответ оборван: это не «ничего не заглушено». */
    fun parse(out: String): State? {
        val lines = out.lines().map { it.trim() }
        if (lines.lastOrNull { it.isNotEmpty() } != "VM_END") return null
        val assistant = MuteVoicePlan.parseProbe(out, MuteVoicePlan.TARGET)
        if (!assistant.complete) return null
        fun v(key: String) = lines.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.trim().orEmpty()
        fun pids(key: String) = v(key).split(' ').mapNotNull { it.toIntOrNull() }
        val loaded = (v("VM_L").toIntOrNull() ?: 0) > 0
        return State(
            assistant, v("VM_F_voice-mute"), pids("VM_P_VoiceMute"), v("VM_S").toIntOrNull(), loaded,
            if (loaded) hookSet(v("VM_K"), v("VM_T").substringBefore('.').toLongOrNull()) else "0",
            v("VM_F_car-voice"), v("VM_A").toIntOrNull(), v("VM_F_avm-voice"), pids("VM_P_AvmMute"), if (loaded) hookMiss(v("VM_K")) else emptySet()
        )
    }

    /** «211259 ver=3 voices=17 bad=0 miss=- set=1 4110 …» → «1 4110 …»; null — строка старая или её нет. */
    internal fun hookSet(alive: String, uptime: Long?): String? {
        val at = alive.substringBefore(' ').toLongOrNull() ?: return null
        if (uptime == null || uptime - at !in 0..HOOK_FRESH_S || " set=" !in alive) return null
        return alive.substringAfter(" set=").trim()
    }

    /** «… miss=4113,phone set=…» из строки хука. */
    internal fun hookMiss(alive: String): Set<String> =
        CarVoicePlan.missAfter(emptySet(), CarVoicePlan.ALL, alive.substringBefore(" set="))

    /**
     * Что осталось заглушено вопреки тумблерам. [items] — чему велено молчать (тумблер выключен — пусто); [owes] — EvoDeck менял AppOps и
     * возврат ещё не подтверждён. [assistantOn] — велено глушить ассистента; [observerOn] — сам тумблер включён: выбранного на руле не
     * глушим, а журнал речи нужен.
     */
    fun leftovers(s: State, assistantOn: Boolean, items: Set<String>, owes: Boolean, observerOn: Boolean = assistantOn): Set<Left> = buildSet {
        if (!assistantOn && s.assistant.uid != null && s.assistant.mode == MuteVoicePlan.MUTED && (ours(s, owes) || observerOn)) add(Left.ASSISTANT)
        if (!observerOn && (s.voicePids.isNotEmpty() || s.flagVoice == "on")) add(Left.OBSERVER)
        if ((items - CarVoicePlan.AVM).isEmpty() && (s.flagHook !in setOf("", "0") || s.hookSet !in setOf(null, "0"))) add(Left.HOOK)
        if (CarVoicePlan.AVM !in items && (s.avmPids.isNotEmpty() || s.flagAvm == "on")) add(Left.AVM)
    }

    /** Флаг лежит на машине: переживает переустановку EvoDeck, когда запись в настройках пропала. */
    private fun ours(s: State, owes: Boolean) = owes || s.flagVoice == "on"

    /** Кто заглушён и чем — для журнала. */
    fun describe(s: State, assistantOn: Boolean, items: Set<String>, owes: Boolean): String {
        val a = s.assistant
        val name = "ассистент ${MuteVoicePlan.TARGET}"
        val assistant = when {
            a.uid == null -> "$name не установлен"
            a.mode == MuteVoicePlan.MUTED -> "$name uid=${a.uid} заглушён, AppOps PLAY_AUDIO=ignore" +
                if (!assistantOn && !ours(s, owes)) " (тумблер выключен, ставил не EvoDeck: включить и выключить тумблер — вернётся)" else ""
            else -> "$name uid=${a.uid} звучит, AppOps PLAY_AUDIO=${a.mode ?: "default"}"
        }
        val observer = if (s.voicePids.isEmpty()) "" else "; журнал речи evo-voice pid=${s.voicePids.joinToString(",")}, не глушит"
        val set = s.hookSet
        val phrases = "фразы машины $SETTINGS uid=1000 pid=${s.settingsPid ?: "—"}: " + when {
            !s.hookLoaded -> "звучат, хука нет" + if ((items - CarVoicePlan.AVM).isNotEmpty()) " (должны молчать, поставит хранитель)" else ""
            set == null -> "неизвестно, хук $HOOK молчит"
            set == "0" -> "звучат, хук $HOOK ничего не глушит"
            else -> "заглушено хуком $HOOK, не AppOps: ${CarVoicePlan.count(CarVoicePlan.parse(set) - s.hookMiss)}"
        }
        val avm = "автопарковка $AVM_HOST uid=${s.avmUid ?: "—"}: " +
            if (s.avmPids.isEmpty()) "звучит" else "заглушена, evo-avmvoice pid=${s.avmPids.joinToString(",")} ставит плееру громкость 0"
        return "$assistant$observer; $phrases; $avm"
    }
}
