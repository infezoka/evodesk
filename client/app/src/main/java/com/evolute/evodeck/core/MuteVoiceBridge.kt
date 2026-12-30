package com.evolute.evodeck.core

import android.app.Application
import android.content.Context
import android.os.Build
import com.evolute.evodeck.core.wheel.WheelAction
import com.evolute.evodeck.core.wheel.WheelGesture
import com.evolute.evodeck.core.wheel.WheelKeys
import com.evolute.evodeck.core.wheel.WheelMapping
import com.evolute.evodeck.core.wheel.WheelMappingStore
import com.evolute.evodeck.core.wheel.WheelVoice
import java.io.File
import java.io.IOException

/**
 * «Глушить голос штатного ассистента» (`mute_voice`, docs/MUTE-VOICE.md) нативно:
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
 * «Не глушить выбранный ассистент» ([KEEP_ID], по умолчанию включено): 27.12.2026 на кнопку голоса выбрали штатного ассистента при
 * включённом глушении — EvoDeck вызывал его и сам же лишал голоса. Теперь выбранный звучит, а выбрали другого — снова молчит
 * ([want], [refreshAsync]).
 *
 * Состояние: `features/f_mute_voice` (пишет дашборд); AppOps переживает перезагрузку сам, помощник — нет.
 * После загрузки оба возвращает BootReceiver, дальше раз в 5 мин проверяет FeatureKeeper ([keep]). Выключение, которое не дошло или не
 * пережило перезагрузку, доделывает [VoiceMutes]: запись `mute_voice_prev_*` живёт, пока возврат не подтверждён с диска ([owes]).
 */
object MuteVoiceBridge {

    const val FEATURE_ID = "mute_voice"
    const val PREF_FILE = "features"
    const val PREF_KEY = "f_$FEATURE_ID"
    /** Тумблер «Не глушить выбранный ассистент». */
    const val KEEP_ID = "voice_keep_chosen"
    const val KEEP_KEY = "f_$KEEP_ID"
    private const val PREV_PREFIX = "mute_voice_prev_"
    private const val LOG_MAX = 32 * 1024L
    /** Дашборд пишет тумблер после [set]: всё это время хранитель не должен поднять выключенное. */
    private const val SETTLE_MS = 60_000L

    @Volatile private var lastSetAt = 0L
    private var helperFails = 0
    private var helperRetryAt = 0L
    /** Что с голосом сделано в этом процессе последним; null — ещё ничего. */
    @Volatile private var applied: MuteVoicePlan.Want? = null

    internal fun resetForTest() {
        applied = null
        lastSetAt = 0L
        helperFails = 0
        helperRetryAt = 0L
    }

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getBoolean(PREF_KEY, false)

    fun keepsChosen(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getBoolean(KEEP_KEY, true)

    /** Штатный ассистент выбран на кнопку голоса или назначен другой кнопке руля. */
    private fun isChosen(app: Context): Boolean = runCatching {
        val saved = app.getSharedPreferences(WheelVoice.PREFS, Context.MODE_PRIVATE).getString(WheelVoice.KEY_TARGET, null)
        val remap = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getBoolean("f_wheel_remap", false)
        MuteVoicePlan.chosen(saved, if (remap) WheelMappingStore(app).load() else null)
    }.getOrDefault(false)

    /** Что должно быть с голосом ассистента при тумблере [on]. */
    fun want(ctx: Context, on: Boolean = isEnabled(ctx)): MuteVoicePlan.Want =
        MuteVoicePlan.want(on, keepsChosen(ctx), on && isChosen(ctx.applicationContext))

    /** Старт процесса: дашборд читает тумблеры с умолчанием «выкл», а «не глушить выбранный» включён. */
    fun init(ctx: Context) {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        if (name != null && name != ctx.packageName) return
        val p = ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        if (!p.contains(KEEP_KEY)) p.edit().putBoolean(KEEP_KEY, true).apply()
    }

    /** Тумблер «Не глушить выбранный ассистент». Глушение выключено — на машине менять нечего. */
    @Synchronized
    fun setKeepChosen(ctx: Context, on: Boolean, shell: (String) -> String): String {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putBoolean(KEEP_KEY, on).apply()
        return if (isEnabled(app)) applyWant(app, want(app), shell) else "сохранено; голос штатного ассистента сейчас не глушится"
    }

    /**
     * Сменили получателя голоса или кнопки: привести звук к новому выбору. Сразу возвращается; [done] — из рабочего потока и только если
     * звук ассистента переключали.
     */
    fun refreshAsync(ctx: Context, done: (String) -> Unit = {}) {
        val app = ctx.applicationContext
        if (!isEnabled(app) || want(app) == applied) return
        Thread({
            val note = runCatching { refresh(app) { cmd -> Applier.shell(app, cmd) } }
                .getOrElse { "звук ассистента не переключён, повторю сам: ${it.message ?: it.javaClass.simpleName}" }
            if (note != null) {
                Journal.line("mute_voice: $note")
                done(note)
            }
        }, "mute-voice").apply { isDaemon = true }.start()
    }

    /** Решаем под замком: пока ждали, выбор мог смениться ещё раз. */
    @Synchronized
    internal fun refresh(app: Context, shell: (String) -> String): String? =
        if (!isEnabled(app) || want(app) == applied) null else applyWant(app, want(app), shell)

    /** Привести AppOps к [want]. Не вышло заглушить — [IOException]; не вышло вернуть звук — ответ это говорит, повторит [VoiceMutes]. */
    private fun applyWant(app: Context, want: MuteVoicePlan.Want, shell: (String) -> String): String {
        applied = null
        lastSetAt = VoiceMutes.now()
        try {
            if (want == MuteVoicePlan.Want.MUTE) return setAppOp(app, true, shell).also { applied = want }
            return runCatching { setAppOp(app, false, shell).also { applied = want } }
                .map { if (want == MuteVoicePlan.Want.CHOSEN) MuteVoicePlan.describe(want) else it }
                .getOrElse { "голос ассистента ещё не вернулся, повторю сам: ${it.message ?: it.javaClass.simpleName}" }
        } finally {
            lastSetAt = VoiceMutes.now()
            VoiceMutes.touch()
        }
    }

    /**
     * Включить/выключить. [shell] — root-shell (вывод целиком). Не вышло включить — [IOException]; отказ помощника тумблер не отменяет:
     * ассистент заглушён, а причина видна в ответе и журнале. Не вышло выключить — тумблер остаётся выключенным, ответ это говорит, а
     * [VoiceMutes] повторяет: вернуть тумблер во «вкл» значило бы глушить дальше вопреки просьбе.
     */
    @Synchronized
    fun set(ctx: Context, on: Boolean, shell: (String) -> String): String {
        val app = ctx.applicationContext
        lastSetAt = VoiceMutes.now()
        try {
            val off = if (on) null else helper(app, false, shell)
            val msg = applyWant(app, want(app, on), shell)
            val h = off ?: helper(app, true, shell)
            helperFails = if (h.ok) 0 else 1
            helperRetryAt = VoiceMutes.now() + MuteVoicePlan.retryMs(helperFails)
            return "$msg; ${MuteVoicePlan.helperNote(on, h)}"
        } finally {
            lastSetAt = VoiceMutes.now()
            VoiceMutes.touch()
        }
    }

    /** EvoDeck менял AppOps ассистента, и возврат ещё не подтверждён. */
    fun owes(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).contains(PREV_PREFIX + MuteVoicePlan.TARGET)

    /** Возврат виден в `appops.xml`: он переживёт перезагрузку. */
    @Synchronized
    fun settled(ctx: Context) {
        if (want(ctx) == MuteVoicePlan.Want.MUTE || VoiceMutes.now() - lastSetAt < SETTLE_MS && lastSetAt > 0L) return
        ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().remove(PREV_PREFIX + MuteVoicePlan.TARGET).apply()
    }

    /**
     * [VoiceReturn], первый шаг: оба тумблера глушения — «выкл», и сразу на диск. Вместе с ними — долг: включали глушение мы, значит, и
     * возвращать нам, даже если питание пропадёт раньше первой команды.
     */
    internal fun disarm(app: Context, was: Boolean) {
        val e = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit()
        if (was && !owes(app)) e.putString(PREV_PREFIX + MuteVoicePlan.TARGET, "default")
        e.putBoolean(PREF_KEY, false).putBoolean(CarVoiceBridge.PREF_KEY, false).commit()
    }

    /**
     * [VoiceReturn]: вернуть AppOps и остановить `evo-voice`. [was] — тумблер был включён; [seen] — состояние машины, null — не прочитано.
     * Режим спрашиваем у системы: `appops.xml` она пишет с опозданием. Снимаем только `ignore`, и только свой.
     */
    @Synchronized
    internal fun giveBack(app: Context, was: Boolean, seen: VoiceMutePlan.State?, shell: (String) -> String): List<VoiceReturnPlan.Step> {
        lastSetAt = VoiceMutes.now()
        try {
            val assistant = runCatching { giveBackOp(app, was, seen, shell) }
                .getOrElse { VoiceReturnPlan.Did.FAILED to (it.message ?: it.javaClass.simpleName) }
            val observer = if (seen != null && seen.voicePids.isEmpty() && seen.flagVoice != "on") VoiceReturnPlan.Did.ALREADY to "не работает"
                else helper(app, false, shell).let { if (it.ok) VoiceReturnPlan.Did.RETURNED to "остановлен" else VoiceReturnPlan.Did.FAILED to "не остановлен: ${it.detail}" }
            helperFails = 0
            helperRetryAt = 0L
            return listOf(
                VoiceReturnPlan.Step(VoiceReturnPlan.Part.ASSISTANT, assistant.first, assistant.second),
                VoiceReturnPlan.Step(VoiceReturnPlan.Part.OBSERVER, observer.first, observer.second)
            )
        } finally {
            lastSetAt = VoiceMutes.now()
            VoiceMutes.touch()
        }
    }

    private fun giveBackOp(app: Context, was: Boolean, seen: VoiceMutePlan.State?, shell: (String) -> String): Pair<VoiceReturnPlan.Did, String> {
        val disk = seen?.assistant
        if (disk != null && disk.uid == null) return VoiceReturnPlan.Did.ABSENT to "${MuteVoicePlan.TARGET} не установлен"
        val out = runCatching { shell(MuteVoicePlan.getCommand(MuteVoicePlan.TARGET)) }.getOrDefault("")
        val live = MuteVoicePlan.parseGetMode(out)
        val mode = live ?: disk?.mode
        if (live == null && disk == null) return VoiceReturnPlan.Did.FAILED to "состояние не прочитано, ADB не ответил"
        val uidBan = MuteVoicePlan.parseUidMode(out)?.takeIf { it in MuteVoicePlan.BANS }
            ?.let { "запрет «$it» стоит на весь uid, EvoDeck такого не ставит; не тронут" }
        val ours = was || owes(app) || seen?.flagVoice == "on"
        // Сейчас разрешено, а в файле ещё наш ignore: вернётся после перезагрузки, если его не дописать. Проследит [VoiceMutes].
        if (ours && !owes(app) && (mode == MuteVoicePlan.MUTED || disk?.mode == MuteVoicePlan.MUTED)) {
            app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putString(PREV_PREFIX + MuteVoicePlan.TARGET, "default").commit()
        }
        return when {
            mode == "deny" -> VoiceReturnPlan.Did.FOREIGN to "запрет «deny» ставил не EvoDeck; не тронут"
            mode == MuteVoicePlan.MUTED && !ours ->
                if (seen == null) VoiceReturnPlan.Did.FAILED to "звук запрещён, но чей запрет — не узнали: ADB не ответил"
                else VoiceReturnPlan.Did.FOREIGN to "звук запрещён (${MuteVoicePlan.OP}=ignore), но ставил не EvoDeck; не тронут. " +
                    "Снять самому: включить и выключить «Глушить голос штатного ассистента»"
            mode == MuteVoicePlan.MUTED || live == null && ours -> {
                val back = MuteVoicePlan.restoreMode(app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).getString(PREV_PREFIX + MuteVoicePlan.TARGET, null))
                setAppOp(app, false, shell)
                applied = MuteVoicePlan.Want.OFF
                when {
                    back in MuteVoicePlan.BANS -> VoiceReturnPlan.Did.FOREIGN to "запрет EvoDeck снят, вернулся прежний «$back»: он стоял до нас"
                    uidBan != null -> VoiceReturnPlan.Did.FOREIGN to "запрет EvoDeck снят, но $uidBan"
                    else -> VoiceReturnPlan.Did.RETURNED to "звук разрешён, ${MuteVoicePlan.OP}: ${mode ?: "?"} → $back"
                }
            }
            uidBan != null -> VoiceReturnPlan.Did.FOREIGN to uidBan
            else -> VoiceReturnPlan.Did.ALREADY to "звук и так разрешён, ${MuteVoicePlan.OP}=${mode ?: "default"}"
        }
    }

    /** Убрать оставшееся после выключенного тумблера или смены выбора. null — не наше дело: снова велено глушить или тумблер только что трогали. */
    @Synchronized
    fun release(ctx: Context, left: Set<VoiceMutePlan.Left>, shell: (String) -> String): Pair<Boolean, String>? {
        val app = ctx.applicationContext
        val want = want(app)
        if (want == MuteVoicePlan.Want.MUTE || (lastSetAt > 0L && VoiceMutes.now() - lastSetAt < SETTLE_MS)) return null
        val done = ArrayList<String>()
        var ok = true
        // Долг записываем до попытки: после остановки evo-voice другого следа, что ignore ставил EvoDeck, не будет.
        if (VoiceMutePlan.Left.ASSISTANT in left && !owes(app)) {
            app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putString(PREV_PREFIX + MuteVoicePlan.TARGET, "default").apply()
        }
        if (VoiceMutePlan.Left.ASSISTANT in left) runCatching { setAppOp(app, false, shell) }
            .onSuccess {
                applied = want
                done += (if (want == MuteVoicePlan.Want.CHOSEN) "ассистент выбран на руле, а молчал: " else "тумблер выключен, а ассистент молчал: ") + it
            }
            .onFailure { ok = false; done += "ассистент всё ещё заглушён: ${it.message ?: it.javaClass.simpleName}" }
        if (VoiceMutePlan.Left.OBSERVER in left && want == MuteVoicePlan.Want.OFF) {
            val h = helper(app, false, shell)
            ok = ok && h.ok
            done += if (h.ok) "остановлен оставшийся evo-voice" else "evo-voice не остановлен: ${h.detail}"
        }
        return if (done.isEmpty()) null else ok to done.joinToString("; ")
    }

    /**
     * Проверка хранителя: вернуть сброшенный AppOps и упавшего помощника. null — всё на месте или тумблер только
     * что переключали; иначе — что сделано и удачно ли.
     */
    @Synchronized
    fun keep(ctx: Context, shell: (String) -> String): Pair<Boolean, String>? {
        val app = ctx.applicationContext
        val now = VoiceMutes.now()
        if (!isEnabled(app) || (lastSetAt > 0L && now - lastSetAt < SETTLE_MS)) return null
        val done = ArrayList<String>()
        var ok = true
        // Выбранного не глушим; если он ещё молчит, звук вернёт VoiceMutes.
        val want = want(app)
        val probe = if (want != MuteVoicePlan.Want.MUTE) null
            else MuteVoicePlan.parseProbe(shell(MuteVoicePlan.probeCommand(MuteVoicePlan.TARGET)), MuteVoicePlan.TARGET)
        if (probe != null && probe.complete && MuteVoicePlan.targetProblem(probe) == null && probe.mode != MuteVoicePlan.MUTED) {
            runCatching { setAppOp(app, true, shell).also { applied = want } }
                .onSuccess { done += "AppOps был ${probe.mode ?: "?"} — $it" }
                .onFailure { ok = false; done += "AppOps: ${it.message ?: it.javaClass.simpleName}" }
        }
        if (now >= helperRetryAt && !MuteVoicePlan.parseHelper(shell(MuteVoicePlan.helperCommand("check"))).ok) {
            val h = helper(app, true, shell)
            helperFails = if (h.ok) 0 else helperFails + 1
            helperRetryAt = VoiceMutes.now() + MuteVoicePlan.retryMs(helperFails)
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
        // Пустой ответ — не «пакета нет»: иначе выключение считалось бы удачным, а ассистент остался бы немым.
        if (!probe.complete) throw IOException(log(app, "${if (on) "on" else "off"}: состояние $pkg не прочитано, ADB не ответил"))
        // Возвращаем и тогда, когда глушить уже нельзя (uid стал общим): это снимает запрет, а не ставит.
        val problem = MuteVoicePlan.targetProblem(probe).takeIf { on || probe.uid == null }
        if (problem != null) {
            // Выключение при отсутствующем пакете — уже «как было», не ошибка.
            if (!on) {
                prefs.edit().remove(PREV_PREFIX + pkg).apply()
                return log(app, "off: $problem — нечего возвращать")
            }
            throw IOException(log(app, "on: $problem"))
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
        // Запись остаётся до [settled]: систему могли выключить раньше, чем AppOps попал на диск, и после загрузки там снова ignore.
        val msg = if (on) "голос ассистента заглушён ($pkg)" else "голос ассистента возвращён ($target)"
        log(app, "${if (on) "on" else "off"}: ok $pkg PLAY_AUDIO=$target")
        Journal.line("Голос ассистента: ${if (on) "заглушён" else "возвращён"} — $pkg uid=${probe.uid}, AppOps PLAY_AUDIO " +
            "${probe.mode ?: "default"} → $target; другие пакеты и uid не тронуты")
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

    /** Что должно быть с голосом штатного ассистента. */
    enum class Want {
        /** Тумблер включён, ассистент не выбран: молчит. */
        MUTE,
        /** Тумблер включён, но ассистент выбран на руле и «Не глушить выбранный ассистент» включено: звучит. */
        CHOSEN,
        /** Тумблер выключен: как было. */
        OFF
    }

    fun want(on: Boolean, keepChosen: Boolean, chosen: Boolean): Want = when {
        !on -> Want.OFF
        keepChosen && chosen -> Want.CHOSEN
        else -> Want.MUTE
    }

    /**
     * Выбран ли штатный ассистент. [savedTarget] — «Куда голос с руля»; null — получателя не выбирали, и это не выбор: иначе глушение
     * не работало бы ни у кого, кто туда не заходил. [mapping] — кнопки руля; null — перехват выключен. «Вызвать штатного помощника» на
     * долгом нажатии 231 не в счёт: его назначает сам EvoDeck ([WheelMappingStore.seedVoice]).
     */
    fun chosen(savedTarget: String?, mapping: WheelMapping?): Boolean =
        savedTarget == WheelVoice.TARGET_SYSTEM || mapping != null && mapping.keyCodes().any { key ->
            WheelGesture.entries.any { g ->
                val b = mapping.binding(key, g)
                b.action == WheelAction.VOICE && b.arg.trim() == WheelVoice.TARGET_SYSTEM ||
                    b.action == WheelAction.ASSISTANT && !(key == WheelKeys.KEY_VOICE && g == WheelGesture.LONG)
            }
        }

    /** Для экранов звука, ответов и журнала. */
    fun describe(w: Want): String = when (w) {
        Want.MUTE -> "штатный ассистент заглушён"
        Want.CHOSEN -> "штатный ассистент звучит: он выбран на руле («Не глушить выбранный ассистент»)"
        Want.OFF -> "штатный ассистент звучит"
    }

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
        r.ok -> "подсказки машины — отдельный тумблер"
        else -> "подсказки машины — отдельный тумблер; журнал речи не ведётся (${r.detail})"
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

    /** [complete] — ответ дошёл целиком; без этого `uid == null` ничего не значит. */
    data class Probe(val uid: Int?, val sharedCount: Int, val mode: String?, val complete: Boolean = true)

    fun parseProbe(out: String, pkg: String): Probe {
        var uid: Int? = null
        var shared = 0
        val xml = StringBuilder()
        var inXml = false
        var complete = false
        for (raw in out.lineSequence()) {
            val t = raw.trim()
            when {
                t == "MV_XML_BEGIN" -> inXml = true
                t == "MV_XML_END" -> { inXml = false; complete = true }
                inXml -> xml.append(t).append('\n')
                t.startsWith("MV_UID=") -> uid = t.removePrefix("MV_UID=").toIntOrNull()
                t.startsWith("MV_SHARED=") -> shared = t.removePrefix("MV_SHARED=").trim().toIntOrNull() ?: 0
            }
        }
        return Probe(uid, shared, modeFromXml(xml.toString(), pkg), complete)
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

    /** Режимы, при которых звука нет. */
    val BANS = setOf(MUTED, "deny")

    /** Только чтение; вывод через файл — как в [setCommand]. */
    fun getCommand(pkg: String): String {
        require(SAFE.matches(pkg))
        return "rm -f $OUT; ${BinderCmd.PROBE}" +
            "${BinderCmd.part("appops get $pkg $OP")} </dev/null >$OUT 2>&1; echo \"MV_GET_RC=\$?\"; cat $OUT 2>/dev/null; rm -f $OUT"
    }

    /** Режим всего uid: «Uid mode: PLAY_AUDIO: ignore». Он важнее режима пакета; EvoDeck его не ставит. */
    fun parseUidMode(out: String): String? =
        Regex("""^\s*Uid mode: $OP:\s*([a-z]+)""", RegexOption.MULTILINE).find(out)?.groupValues?.get(1)?.takeIf { it in MODES }

    /** Режим из вывода `appops get <pkg> PLAY_AUDIO`: `PLAY_AUDIO: ignore; time=…`. */
    fun parseGetMode(out: String): String? {
        val m = Regex("""^\s*$OP:\s*([a-z]+)""", RegexOption.MULTILINE).find(out) ?: run {
            // Без записи `appops get` печатает «No operations.» — это default. Есть только режим uid — у пакета записи тоже нет.
            return if (out.contains("No operations") || parseUidMode(out) != null) "default" else null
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
