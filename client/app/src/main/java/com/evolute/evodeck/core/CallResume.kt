package com.evolute.evodeck.core

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import java.io.File

/**
 * Чистая логика «продолжить плеер после звонка» (docs/CALL-MEDIA-RESUME.md), JVM-тесты.
 *
 * Факт с машины (1.101, logcat 2026-12-22 19:17–19:36): на звонок по BT плеер
 * (Yandex Music Lite) получает `LOSS_TRANSIENT`; при завершении звонка
 * `com.android.bluetooth/a2dpsink` запрашивает фокус (`REQUEST_DELAYED`), получает его,
 * как только HFP отпускает, и плеер так и не получает `AUDIOFOCUS_GAIN` — сам не
 * продолжает. Поэтому после звонка шлём `play()` в сессию именно того плеера, что
 * играл перед звонком; ничего другого (Яндекс Музыку «по умолчанию») не поднимаем.
 */
class CallResumeLogic(
    /** Плеер считается «игравшим перед звонком», если играл не раньше, чем столько мс назад. */
    private val recentMs: Long = RECENT_MS,
    /** После такого долгого звонка не продолжаем (пользователь мог забыть о музыке). */
    private val maxCallMs: Long = MAX_CALL_MS
) {
    @Volatile
    var inCall: Boolean = false
        private set
    var candidate: String? = null
        private set
    private var callStartMs = 0L

    /** Пользователь сам управлял плеером во время этого звонка: кандидата больше не подбираем. */
    private var userTook = false

    /** Растёт на каждое продолжение, новый звонок и действие пользователя: старые повторы молчат. */
    private var generation = 0

    /**
     * Процесс перезапустился посреди звонка: вернуть кандидата, которого запомнил прошлый процесс
     * (null — не запомнен). [startedMs] — начало звонка по `elapsedRealtime`.
     */
    fun restore(pkg: String?, startedMs: Long) {
        inCall = true
        userTook = false
        candidate = pkg?.takeIf(::resumable)
        callStartMs = startedMs
    }

    /** Начало текущего звонка (`elapsedRealtime`) — для сохранения. */
    val callStartedMs: Long get() = callStartMs

    /** Начать продолжение; результат — ключ для [isCurrent]. */
    fun beginResume(): Int = ++generation

    /** Можно ли ещё слать play(): нет нового звонка и пользователь не вмешался. */
    fun isCurrent(gen: Int): Boolean = gen == generation && !inCall

    /** Ручная play/pause: дальше решает пользователь, отложенные повторы не нужны. */
    fun userAction() {
        generation++
        candidate = null
        if (inCall) userTook = true
    }

    /**
     * Смена состояния телефона. [playingPkg] — пакет, играющий сейчас (null — ничего),
     * [lastPkg]/[lastPlayingAtMs] — последний игравший пакет и когда его видели играющим.
     * Возвращает пакет, который надо продолжить (только на переходе «звонок → нет звонка»).
     */
    fun onPhoneState(
        inCallNow: Boolean,
        nowMs: Long,
        playingPkg: String?,
        lastPkg: String?,
        lastPlayingAtMs: Long
    ): String? {
        if (inCallNow == inCall) {
            // Звонок идёт, а кандидата ещё нет (плеер стал на паузу чуть позже) — дозаписать.
            if (inCallNow && candidate == null && !userTook) {
                candidate = pick(playingPkg, lastPkg, lastPlayingAtMs, nowMs)
            }
            return null
        }
        inCall = inCallNow
        userTook = false
        if (inCallNow) {
            generation++ // новый звонок обрывает незавершённое продолжение
            callStartMs = nowMs
            candidate = pick(playingPkg, lastPkg, lastPlayingAtMs, nowMs)
            return null
        }
        val c = candidate
        candidate = null
        if (c == null) return null
        if (nowMs - callStartMs > maxCallMs) return null
        return c
    }

    private fun pick(playingPkg: String?, lastPkg: String?, lastAt: Long, now: Long): String? {
        playingPkg?.takeIf { resumable(it) }?.let { return it }
        if (lastPkg != null && resumable(lastPkg) && lastAt > 0L && now - lastAt in 0..recentMs) return lastPkg
        return null
    }

    companion object {
        const val RECENT_MS = 8_000L
        const val MAX_CALL_MS = 60 * 60_000L

        /** BT-телефон (A2DP) сам решает, продолжать ли; telecom/свой пакет — не плееры. */
        private val EXCLUDED = setOf(
            "com.android.bluetooth",
            "com.android.server.telecom",
            "com.evolute.evodeck"
        )

        fun resumable(pkg: String?): Boolean = !pkg.isNullOrBlank() && pkg !in EXCLUDED

        /** Пакет, который можно запомнить как «игравший»: BT-музыка телефона — да, служебные — нет. */
        fun isPlayer(pkg: String?): Boolean = resumable(pkg) || pkg == "com.android.bluetooth"
    }
}

/**
 * Шаги продолжения одного плеера: что сделать на очередной проверке. Чистая логика, JVM-тесты.
 *
 * Кинопоиск на машине (21.12.2026) дважды не заиграл за 3 с после `play()`; причина не установлена:
 * состояние сессии тогда не писалось. Поэтому: загрузку ждём, молчание — повторяем вторым способом
 * (клавиша в ту же сессию), сессию, которая появилась не сразу, — ждём.
 *
 * Я.Музыка Car (29.12.2026): `play()`, `play()` и клавиша ушли, а сессия 21 с стояла в PAUSED. Для неё
 * вторая попытка — [Step.RESET], затем клавиша и её собственный сервис/receiver. Каждый способ — один раз.
 * PAUSED само по себе успехом не считается; успех — PLAYING либо позиция, которая идёт ([PausedProgress]).
 */
class ResumePlan(
    private val target: String,
    private val starterAllowed: Boolean = target in STARTER_PACKAGES,
    resetAllowed: Boolean = target in RESET_PACKAGES
) {
    enum class Step { DONE, CANCEL, WAIT, PLAY, RESET, BUTTON, STARTER, GIVE_UP }

    private val commands = listOf(Step.PLAY, if (resetAllowed) Step.RESET else Step.PLAY, Step.BUTTON)
    private var sent = 0
    private var starterUsed = false
    private var settled = 0
    private val progress = PausedProgress()

    /**
     * [playingPkg] — кто играет сейчас; [hasSession]/[state]/[positionMs] — сессия [target]; [elapsedMs] — с
     * начала продолжения. Играет другой плеер (включил пользователь, музыка телефона) — CANCEL, не перебиваем.
     */
    fun next(playingPkg: String?, hasSession: Boolean, state: Int?, elapsedMs: Long, positionMs: Long? = null): Step {
        if (playingPkg == target) return Step.DONE
        if (playingPkg != null) return Step.CANCEL
        val moves = progress.note(state.takeIf { hasSession }, positionMs, elapsedMs)
        if (moves >= PausedProgress.CONFIRM) return Step.DONE
        if (elapsedMs >= TOTAL_MS) return Step.GIVE_UP
        if (!hasSession) {
            if (elapsedMs < SESSION_WAIT_MS) return Step.WAIT
            return starterOr(Step.GIVE_UP)
        }
        if (MediaStartPlan.isLoading(state)) return Step.WAIT
        // Похоже, уже играет: проверяем ещё раз, новых команд не шлём.
        if (moves > 0) return Step.WAIT
        if (sent < commands.size) return commands[sent++]
        // Счётчик — только после STARTER: у него тоже должна быть проверка на ответ.
        if (starterAllowed && !starterUsed) return starterOr(Step.WAIT)
        return if (settled++ < SETTLE_CHECKS) Step.WAIT else Step.GIVE_UP
    }

    private fun starterOr(other: Step): Step {
        if (!starterAllowed || starterUsed) return other
        starterUsed = true
        return Step.STARTER
    }

    companion object {
        /** Кого поднимать через его собственный сервис/receiver; Яндекс Музыку Lite и полную — никогда. */
        val STARTER_PACKAGES = setOf("ru.kinopoisk", MusicPackages.YANDEX_MUSIC_CAR)

        /** Кому вторая попытка — pause()+play() вместо голого повтора play(). */
        val RESET_PACKAGES = setOf(MusicPackages.YANDEX_MUSIC_CAR)
        const val SESSION_WAIT_MS = 10_000L
        const val TOTAL_MS = 20_000L

        /** Сколько проверок ждать после последнего способа: дальше слать нечего, тянуть до [TOTAL_MS] незачем. */
        const val SETTLE_CHECKS = 1
    }
}

/**
 * Плеер заявляет PAUSED, а позиция в сессии идёт со скоростью часов — значит, звук есть, просто состояние
 * не обновилось. Один сдвиг бывает и от перемотки или загрузки трека, поэтому нужны [CONFIRM] подряд.
 */
internal class PausedProgress {
    private var position: Long? = null
    private var at = 0L
    private var moves = 0

    /** Новая проверка; результат — сколько раз подряд позиция шла. */
    fun note(state: Int?, positionMs: Long?, nowMs: Long): Int {
        val pos = positionMs?.takeIf { state == android.media.session.PlaybackState.STATE_PAUSED && it >= 0L }
        val before = position
        val passed = nowMs - at
        moves = if (pos != null && before != null && passed > 0L &&
            (pos - before) in passed / 2..passed * 3 / 2
        ) moves + 1 else 0
        position = pos
        at = nowMs
        return moves
    }

    companion object {
        const val CONFIRM = 2
    }
}

/**
 * Продолжение воспроизведения после звонка. Сигнал звонка — системный
 * `android.intent.action.PHONE_STATE` (на машине приходит и для звонков по BT/HFP,
 * см. logcat `PHONE_STATE` в моменты начала/конца звонка); нужен `READ_PHONE_STATE`
 * (в манифесте, выдаёт SelfGrant). Без разрешения ресивер молчит — поведение штатное.
 * Только основной процесс. Журнал — `files/call-resume.log`.
 */
object CallResume {
    private const val FIRST_DELAY_MS = 1_500L
    private const val RETRY_MS = 2_500L
    private const val PREFS = "call_resume"
    private const val LOG_MAX = 32 * 1024L

    private val main = Handler(Looper.getMainLooper())
    private val logic = CallResumeLogic()
    private var registered = false
    @Volatile private var appCtx: Context? = null

    /** Идёт звонок (по PHONE_STATE; без разрешения всегда false). */
    val inCall: Boolean get() = logic.inCall

    /** Пользователь сам нажал play/pause (виджет, руль): отложенные play() отменить. С любого потока. */
    fun onUserToggle() {
        val act = Runnable {
            logic.userAction()
            appCtx?.let(::remember)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) act.run() else main.post(act)
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!isMainProcess(app)) return
        appCtx = app
        main.post {
            if (registered) return@post
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val st = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
                    onState(app, st != TelephonyManager.EXTRA_STATE_IDLE, st)
                }
            }
            runCatching {
                app.registerReceiver(r, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED))
                registered = true
                // Строка на старте: пустой журнал после звонка иначе не отличить от «права нет».
                val granted = app.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                log(app, "start READ_PHONE_STATE=${if (granted) "granted" else "нет — звонки не видны"}")
                if (granted) restoreCall(app)
            }.onFailure { log(app, "register failed: ${it.message}") }
        }
    }

    private fun onState(ctx: Context, inCall: Boolean, raw: String) {
        val st = MediaMonitor.state.value
        val playing = MediaMonitor.playingPackage(ctx) ?: if (st.playing) st.packageName else null
        val wasInCall = logic.inCall
        val target = logic.onPhoneState(
            inCallNow = inCall,
            nowMs = SystemClock.elapsedRealtime(),
            playingPkg = playing,
            lastPkg = MediaMonitor.lastPlayingPackage,
            lastPlayingAtMs = MediaMonitor.lastPlayingAtMs
        )
        if (inCall != wasInCall) {
            log(ctx, "phone $raw playing=${playing ?: "-"} last=${MediaMonitor.lastPlayingPackage ?: "-"} candidate=${logic.candidate ?: "-"}")
            com.evolute.evodeck.core.dialplus.DialPlus.onCall(ctx, inCall)
        }
        remember(ctx)
        if (inCall && !wasInCall) MediaStarter.cancel() // не запускать плеер поверх разговора
        if (inCall || target == null) return
        val gen = logic.beginResume()
        val plan = ResumePlan(target)
        val startedAt = SystemClock.elapsedRealtime()
        main.postDelayed({ attempt(ctx, target, plan, startedAt, gen) }, FIRST_DELAY_MS)
    }

    private fun attempt(ctx: Context, target: String, plan: ResumePlan, startedAt: Long, gen: Int) {
        if (!logic.isCurrent(gen)) return
        val ses = MediaMonitor.pkgSession(ctx, target)
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        val playing = MediaMonitor.playingPackage(ctx)
        val step = plan.next(playing, ses.present, ses.state, elapsed, ses.positionMs)
        val ok = runCatching {
            when (step) {
                ResumePlan.Step.PLAY -> MediaMonitor.playPackage(ctx, target)
                ResumePlan.Step.RESET -> MediaMonitor.resetPlay(ctx, target)
                ResumePlan.Step.BUTTON -> MediaMonitor.buttonPlay(ctx, target)
                ResumePlan.Step.STARTER -> MediaStarter.playOnly(ctx, target)
                else -> true
            }
        }.getOrDefault(false)
        log(ctx, "resume $target: $step +${elapsed / 1000}с ok=$ok ${ses.describe}" +
            when {
                step == ResumePlan.Step.CANCEL -> " играет $playing"
                step == ResumePlan.Step.DONE && playing != target -> " позиция идёт"
                else -> ""
            })
        when (step) {
            ResumePlan.Step.DONE, ResumePlan.Step.CANCEL, ResumePlan.Step.GIVE_UP -> return
            else -> main.postDelayed({ attempt(ctx, target, plan, startedAt, gen) }, RETRY_MS)
        }
    }

    private fun bootCount(ctx: Context): Int = runCatching {
        android.provider.Settings.Global.getInt(ctx.contentResolver, android.provider.Settings.Global.BOOT_COUNT)
    }.getOrDefault(-1)

    /** Кандидат текущего звонка на диск: EvoDeck может быть обновлён или выгружен посреди разговора. */
    private fun remember(ctx: Context) {
        runCatching {
            val e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            val pkg = logic.candidate.takeIf { logic.inCall }
            if (pkg == null) e.clear()
            else e.putString("pkg", pkg).putLong("at", logic.callStartedMs).putInt("boot", bootCount(ctx))
            e.apply()
        }
    }

    /** Старт процесса: идёт ли звонок и кого запомнил прошлый процесс (та же загрузка). */
    private fun restoreCall(ctx: Context) {
        runCatching {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            @android.annotation.SuppressLint("MissingPermission")
            val inCall = ctx.getSystemService(android.telecom.TelecomManager::class.java)?.isInCall == true
            if (inCall && !logic.inCall) {
                val now = SystemClock.elapsedRealtime()
                val at = p.getLong("at", -1L)
                val same = p.getInt("boot", -2) == bootCount(ctx) && at in 0..now
                logic.restore(if (same) p.getString("pkg", null) else null, if (same) at else now)
                log(ctx, "start: звонок уже идёт, candidate=${logic.candidate ?: "-"}")
            } else if (!inCall && p.contains("pkg")) {
                p.edit().clear().apply()
            }
        }.onFailure { log(ctx, "start: состояние звонка не прочитано — ${it.message}") }
    }

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "call-resume.log")
            if (f.length() > LOG_MAX) f.renameTo(File(ctx.filesDir, "call-resume.log.1"))
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}
