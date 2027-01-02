package com.evolute.evodeck.core.keep

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.avas.AvasKeeper
import com.evolute.evodeck.core.power.PowerGate
import com.evolute.evodeck.feature.FeatureCatalog
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Хранитель включённых функций (docs/FEATURE-PERSISTENCE.md).
 *
 * Агенты EvoDeck (голос ассистента, «+» в номерах, свайп, обложка, установка APK) живут в чужих
 * процессах и пропадают, когда хост перезапускается (ребут, сон ГУ, LMK). AVAS держит отдельно
 * [AvasKeeper]. BootReceiver применяет тумблеры один раз и пропускает их, если ADB
 * поднялся поздно, — дальше их никто не возвращал.
 *
 * Один корутин-цикл в основном процессе:
 * * спит, пока [PowerGate.awake] == false (ни wakelock'ов, ни будильников — ГУ не будим);
 * * после пробуждения/старта первая проверка агентов — через 20 с;
 * * пока ГУ не спит — раз в [KeeperPlan.TICK_MS] одна root-команда (pidof + cat маркеров),
 *   инжект только если pid хоста сменился (лимит попыток на pid, повтор в тот же pid опасен);
 * * кнопки руля — через [WheelKeyService.ensure] (у WheelAgentSync проверка версии/маркера);
 * * ADB не поднят — тихо ждём; после серии отказов изредка поднимаем его полностью.
 */
object FeatureKeeper {

    private val started = AtomicBoolean(false)
    private const val LOG_MAX = 64 * 1024L
    /** Напоминание «ДВС на стоянке» убрано: канал прошлых версий снимаем вместе с висящим уведомлением. */
    private const val OLD_IDLE_CHANNEL = "engine_idle"
    private const val PROBE_TIMEOUT_MS = 15_000L
    private const val ADB_HEAL_TIMEOUT_MS = 60_000L
    /** Проверка AppOps и помощника «Глушить голос штатного ассистента» (mute_voice) раз в 5 мин. */
    private const val MUTE_CHECK_MS = 5 * 60_000L
    /** Инъекция (до 20 с) и ожидание хука (12 с). */
    private const val CAR_VOICE_TIMEOUT_MS = 45_000L

    /**
     * экземпляр для проб: `AdbShell.shell(deadline, …)` закрывает кэшированную сессию
     * экземпляра, и общий [Applier] оборвал бы чужой идущий вызов. Закрывается на сон.
     */
    private var probeShell: AdbShell? = null
    private var lastMuteCheckAt = 0L
    private var lastCarVoiceCheckAt = 0L
    private val tries = HashMap<String, KeeperPlan.Tries>()
    private val lastLog = HashMap<String, String>()
    private var adbFails = 0
    private var lastAdbHealAt = 0L

    /** Идемпотентно; в не-основных процессах (`:cluster`) — ничего. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!isMainProcess(app)) return
        runCatching { PowerGate.init(app) }
        // Сборка ГУ и версии пакетов: изменились — профиль совместимости снимается заново.
        runCatching { com.evolute.evodeck.core.compat.CompatRuntime.start(app) }
        // AVAS — свой цикл по событиям: здешний шаг и чужие проверки задерживали бы ответ.
        runCatching { AvasKeeper.start(app) }.onFailure { Journal.err("AVAS", it) }
        // «Плюс в номерах»: ресивер живёт в процессе EvoDeck — поднять при каждом старте процесса.
        runCatching { com.evolute.evodeck.core.dialplus.DialPlus.ensure(app) }
            .onFailure { Journal.err("dial_plus", it) }
        // Совместимость с ускорителем карт: после ребута его автозапуск может
        // сорваться на `settings` из su-домена — доделываем активацию сами.
        // Выключатель f_speedup_keep (prefs features, по умолчанию on).
        if (com.evolute.evodeck.core.speedup.SpeedupKeep.enabled(app)) {
            runCatching { com.evolute.evodeck.core.speedup.SpeedupKeep.ensureAsync(app, "start") }
                .onFailure { Journal.err("speedup_keep", it) }
        }
        // Затемнение полос SystemUI: если оно включено — хук поднимается/проверяется.
        runCatching { com.evolute.evodeck.core.dim.BarDim.ensureAsync(app) }
            .onFailure { Journal.err("bar_dim", it) }
        // USB-модем: демон обвязки и хук значка (после ребута/перезапуска SystemUI).
        runCatching { com.evolute.evodeck.core.modem.ModemController.ensureAsync(app) }
            .onFailure { Journal.err("modem", it) }
        // Затемнение приборки: вернуть после смены режима езды.
        runCatching { com.evolute.evodeck.core.cluster.ClusterDimKeeper.start(app) }
            .onFailure { Journal.err("cluster_dim", it) }
        // Полный экран EvoDeck: полосы SystemUI прячутся, только пока наш экран впереди.
        runCatching { com.evolute.evodeck.core.fullscreen.EvoFullscreen.attach(app) }
            .onFailure { Journal.err("evodeck_fullscreen", it) }
        if (!started.compareAndSet(false, true)) return
        // Обложка штатной карточки media.listen — один раз на старте. Дальше её видит проба цикла: раньше каждое открытие
        // EvoDeck запускало скрипт ради «already resident».
        runCatching { com.evolute.evodeck.core.CoverBridge.ensureAsync(app, "start") }
            .onFailure { Journal.err("cluster_cover", it) }
        runCatching {
            app.getSystemService(android.app.NotificationManager::class.java)?.deleteNotificationChannel(OLD_IDLE_CHANNEL)
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { loop(app) }.onFailure {
                Journal.err("keeper: цикл остановлен", it)
                started.set(false)
            }
        }
    }

    private suspend fun loop(app: Context) {
        var prevAwake: Boolean? = null
        var nextTickAt = 0L
        var lastWakeEpoch = PowerGate.wakeEpoch
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            if (!PowerGate.awake.value) {
                if (prevAwake != false) {
                    log(app, "sleep: проверки на паузе")
                    closeSessions()
                }
                prevAwake = false
                PowerGate.awake.first { it }
                continue
            }
            // Экран погашен, но awake (ещё в grace/движение): закрыть сессии, ждать SCREEN_ON.
            if (!PowerGate.screenOnFlow.value) {
                closeSessions()
                withTimeoutOrNull(KeeperPlan.TICK_MS) { PowerGate.screenOnFlow.first { it } }
                continue
            }
            var now = SystemClock.elapsedRealtime()
            // Пробуждение: awake false→true ИЛИ экран мигнул off→on внутри grace (awake не менялся).
            val epoch = PowerGate.wakeEpoch
            val epochChanged = epoch != lastWakeEpoch
            lastWakeEpoch = epoch
            if (KeeperPlan.isWake(prevAwake, true) || epochChanged) {
                log(app, if (prevAwake == null) "start" else "wake")
                nextTickAt = now + KeeperPlan.FIRST_TICK_AFTER_WAKE_MS
            }
            prevAwake = true

            now = SystemClock.elapsedRealtime()
            if (now >= nextTickAt) {
                runCatching { tick(app) }.onFailure { note(app, "tick", "err", "keeper: ${it.message}") }
                nextTickAt = SystemClock.elapsedRealtime() + KeeperPlan.TICK_MS
            }

            now = SystemClock.elapsedRealtime()
            val waitMs = nextTickAt - now
            // Ждём шаг или засыпание ГУ (тогда сразу на паузу).
            withTimeoutOrNull(waitMs.coerceIn(1_000L, KeeperPlan.TICK_MS)) { PowerGate.awake.first { !it } }
        }
    }

    private fun closeSessions() {
        runCatching { probeShell?.close() }
        probeShell = null
    }

    /** Одна root-команда без DoIP: null — ADB не отвечает (тогда изредка лечим его полностью). */
    private fun probe(app: Context): KeeperPlan.Snapshot? {
        val adbShell = probeShell ?: AdbShell(app).also { probeShell = it }
        val snap = runCatching {
            KeeperPlan.parseProbe(
                adbShell.shell(Deadline.after(PROBE_TIMEOUT_MS), KeeperPlan.probeCommand(KeeperPlan.AGENTS))
            )
        }.getOrNull()?.takeIf { it.ok }
        if (snap != null) {
            if (adbFails > 0) note(app, "adb", "up", "keeper: ADB отвечает")
            adbFails = 0
            // «Отладку по USB» могли включить руками: право на следующую загрузку берём сразу.
            if (!com.evolute.evodeck.core.AdbAutoEnable.canWrite(app)) {
                runCatching { com.evolute.evodeck.core.AdbPersist.ensure(app, adbShell.adb()) }
            }
            return snap
        }
        adbFails++
        note(app, "adb", "down", "keeper: ADB не отвечает — жду")
        val now = SystemClock.elapsedRealtime()
        if (KeeperPlan.shouldHealAdb(adbFails, lastAdbHealAt, now)) {
            lastAdbHealAt = now
            val ok = runCatching { adbShell.ensureAdb(Deadline.after(ADB_HEAL_TIMEOUT_MS)); true }.getOrDefault(false)
            log(app, "adb heal: ${if (ok) "поднят" else "не поднят"}")
        }
        return null
    }

    private fun tick(app: Context) {
        val snap = probe(app) ?: return
        // Голос и камеры Навигатора: после обновления APK служба доступности бывает включена, но мертва. Здоровая — без ADB.
        probeShell?.let { sh -> com.evolute.evodeck.core.navi.NaviA11yGuard.check(app, "хранитель") { sh.adb() } }
        val prefs = app.getSharedPreferences("features", Context.MODE_PRIVATE)
        for (spec in KeeperPlan.AGENTS) {
            val key = "f_${spec.featureId}"
            val enabled = if (prefs.contains(key)) prefs.getBoolean(key, spec.defaultOn) else spec.defaultOn
            val probe = snap.agents[spec.featureId]
            val now = SystemClock.elapsedRealtime()
            when (KeeperPlan.decide(enabled, probe, tries[spec.featureId], now)) {
                KeeperPlan.Action.REAPPLY -> {
                    val pid = probe!!.pid
                    tries[spec.featureId] = KeeperPlan.recordTry(tries[spec.featureId], pid, now)
                    val out = reapply(app, spec)
                    val ok = out.contains("APPLY_OK")
                    if (ok) tries[spec.featureId] = KeeperPlan.recordSuccess(pid, SystemClock.elapsedRealtime())
                    note(app, spec.featureId, "$pid/${if (ok) "ok" else "fail"}",
                        "keeper: ${spec.featureId} pid=$pid (маркер ${probe.marker.ifEmpty { "—" }}" +
                            (if (probe.hbFresh == false) ", heartbeat протух" else "") + ") — ${out.take(120)}")
                }
                KeeperPlan.Action.BACKOFF -> note(app, spec.featureId, "${probe?.pid}/backoff",
                    "keeper: ${spec.featureId} pid=${probe?.pid} — агент не встал, жду смены процесса")
                else -> Unit
            }
        }
        // «Сон без перезагрузки»: сторож-скрипт мог не подняться на загрузке (поздний ADB).
        if (KeeperPlan.camrestNeedsStart(prefs.getBoolean("f_${FeatureCatalog.ACC_CAMREST}", false), snap)) {
            val out = runCatching {
                KeeperPlan.applyUnlessOff(
                    { prefs.getBoolean("f_${FeatureCatalog.ACC_CAMREST}", false) },
                    { Applier.applyScript(app, "evo-camrest.sh", "start").lines().lastOrNull { it.isNotBlank() } ?: "" },
                    { Applier.applyScript(app, "evo-camrest.sh", "stop") }
                ) ?: "выключено"
            }.getOrElse { "error: ${it.message}" }
            note(app, "camrest", if (out.contains("APPLY_OK")) "ok" else "fail", "keeper: camrest — ${out.take(120)}")
        }
        // Фиксы прошивки: логи (logd/prune/systemlogserver/tcpdump) — read-only check,
        // при сбросе после ребута/сна переприменяем (docs/FIRMWARE-LOG-FIXES.md).
        val f = probeShell
        if (f != null) {
            val msg = runCatching {
                com.evolute.evodeck.core.LogFixBridge.keep(app, 0L) { cmd ->
                    f.shell(Deadline.after(10_000L), cmd)
                }
            }.getOrNull()
            if (msg != null) {
                log(app, msg)
                Journal.line("keeper: $msg")
            }
        }
        // Кнопки руля: отдельная проверка маркера/версии и лимит в WheelAgentSync.guard.
        if (com.evolute.evodeck.core.wheel.WheelKeyService.enabledInPrefs(app)) {
            runCatching { com.evolute.evodeck.core.wheel.WheelKeyService.ensure(app) }
        }
        // Обложка: если хук жив по probe — не тратим ADB-сессию на полный ensure.
        if (!snap.coverAlive) {
            runCatching { com.evolute.evodeck.core.CoverBridge.ensureAsync(app, "keeper") }
        }
        // Полосы SystemUI: пока затемнение включено, раз в минуту проверяем/поднимаем хук
        // (после перезапуска SystemUI или пересоздания окон).
        runCatching { com.evolute.evodeck.core.dim.BarDim.ensureAsync(app) }
        // USB-модем: демон обвязки и хук значка в SystemUI (после ребута/перезапуска SystemUI).
        runCatching { com.evolute.evodeck.core.modem.ModemController.ensureAsync(app) }
        // Ускоритель карт: если после ребута ускорение не активировалось —
        // выставляем boot_count в его prefs и поднимаем watchdog/сервисы.
        if (prefs.getBoolean(com.evolute.evodeck.core.speedup.SpeedupKeep.PREF_KEY, true)) {
            runCatching { com.evolute.evodeck.core.speedup.SpeedupKeep.ensureAsync(app, "keeper") }
        }
        // Установка APK: если bind-mount на месте — не тратим ADB-сессию.
        if (!snap.installAllowMounted) {
            runCatching { com.evolute.evodeck.core.InstallAllowBridge.ensureAsync(app, "keeper") }
        }
        // Автоматические разрешения на обновления: тумблер и старый install_allow не зависят друг от друга.
        if (com.evolute.evodeck.core.InstallAutoGrant.isEnabled(app)) {
            runCatching { com.evolute.evodeck.core.InstallAutoGrant.ensureAsync(app, "keeper") }
        }
        // Голос ассистента: AppOps PLAY_AUDIO мог сброситься после ребута — проверяем раз в 5 мин.
        val muteNow = SystemClock.elapsedRealtime()
        if (muteNow - lastMuteCheckAt >= MUTE_CHECK_MS &&
            com.evolute.evodeck.core.MuteVoiceBridge.isEnabled(app)
        ) {
            lastMuteCheckAt = muteNow
            val sh = probeShell
            if (sh != null) {
                val res = runCatching {
                    com.evolute.evodeck.core.MuteVoiceBridge.keep(app) { cmd -> sh.shell(Deadline.after(PROBE_TIMEOUT_MS), cmd) }
                }.getOrElse { false to "error: ${it.message ?: it.javaClass.simpleName}" }
                if (res != null) {
                    note(app, "mute_voice", "${res.first} ${res.second.take(60)}", "keeper: mute_voice — ${res.second.take(200)}")
                }
            }
        }
        // Глушители после выключенного тумблера, сорванного выключения или перезагрузки — вернуть звук.
        probeShell?.let { sh ->
            val res = runCatching {
                com.evolute.evodeck.core.VoiceMutes.keep(app) { cmd -> sh.shell(Deadline.after(CAR_VOICE_TIMEOUT_MS), cmd) }
            }.getOrElse { false to "error: ${it.message ?: it.javaClass.simpleName}" }
            if (res != null) note(app, "voice_mutes", "${res.first} ${res.second.take(60)}", "keeper: глушители — ${res.second.take(300)}")
        }
        // «Глушить только подсказки машины»: хук пропадает с перезапуском Настроек.
        val cvShell = probeShell
        if (cvShell != null && muteNow - lastCarVoiceCheckAt >= MUTE_CHECK_MS &&
            com.evolute.evodeck.core.CarVoiceBridge.isEnabled(app)
        ) {
            lastCarVoiceCheckAt = muteNow
            val res = runCatching {
                com.evolute.evodeck.core.CarVoiceBridge.keep(app) { cmd -> cvShell.shell(Deadline.after(CAR_VOICE_TIMEOUT_MS), cmd) }
            }.getOrElse { false to "error: ${it.message ?: it.javaClass.simpleName}" }
            if (res != null) note(app, "car_voice", "${res.first} ${res.second.take(60)}", "keeper: car_voice — ${res.second.take(200)}")
        }
        // Хранитель: camrest, logfix, install_allow, mute_voice, car_voice и лечение ADB.
    }

    /** Напрямую скрипт, без CapabilityExecutor: его откат (off) при сбое выключил бы функцию. */
    private fun reapply(app: Context, spec: KeeperPlan.AgentSpec): String =
        runCatching { com.evolute.evodeck.core.ApplyReply.result(spec.script, Applier.applyScript(app, spec.script, "on")) }
            .getOrElse { "error: ${it.message ?: it.javaClass.simpleName}" }

    /** В Journal и keeper.log — только смена состояния по ключу (без спама раз в минуту). */
    private fun note(app: Context, id: String, state: String, msg: String) {
        if (KeeperPlan.shouldLog(lastLog[id], state)) {
            lastLog[id] = state
            log(app, msg)
            Journal.line(msg)
        }
    }

    private fun log(app: Context, msg: String) {
        runCatching {
            val f = File(app.filesDir, "keeper.log")
            if (f.length() > LOG_MAX) f.renameTo(File(app.filesDir, "keeper.log.1"))
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }
}
