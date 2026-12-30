package com.evolute.evodeck.core

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.evolute.evodeck.core.perm.PermExec
import com.evolute.evodeck.core.perm.PermissionManager
import com.evolute.evodeck.core.perm.SelfGrantPlan
import com.evolute.evodeck.core.power.PowerGate
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Автоматическое разрешение установки обновлений сторонним приложениям (docs/APK-INSTALL.md).
 *
 * 1.140: было отключено — `appops set ... REQUEST_INSTALL_PACKAGES allow` для `com.zjinnova.zlink`
 * с общим **uid 1000** (`sharedUserId=android.uid.system`) убивал весь UID 1000: `media.listen`
 * (обложка), `com.seres.avm` (360), приборку, лаунчер, Настройки и ускоритель.
 *
 * 1.141: та же логика, что у SelfGrant (`Обслуживание`/разрешения):
 *  - берём только настоящие сторонние приложения с `uid >= 10000` — системный uid 1000 и
 *    пакеты с общим системным uid (`android.uid.*`) не трогаем никогда: смена appop убивает весь uid;
 *  - сначала читаем `/data/system/appops.xml` и **пропускаем уже разрешённые** (`op 66 = allow`),
 *    поэтому повторный `appops set` не убивает приложение на каждой загрузке;
 *  - явный запрет (`ignore`/`deny`) — решение человека в системных настройках, его не отменяем;
 *  - `appops set` делаем только для реально неразрешённых, по одному, через `PermExec.wrap`;
 *  - `cat appops.xml` недоступен/неполный — ничего не меняем и пишем ошибку.
 *
 * Тумблер `features/f_install_auto` (по умолчанию ВКЛ). Журнал — `files/installallow-bridge.log`
 * и строки `установка обновлений: auto(...)` в `journal.log`.
 */
object InstallAutoGrant {

    const val FEATURE_ID = "install_auto"
    const val PERMISSION = "android.permission.REQUEST_INSTALL_PACKAGES"
    const val OP = "REQUEST_INSTALL_PACKAGES"
    const val PREF_FILE = "features"
    const val PREF_KEY = "f_$FEATURE_ID"
    const val DEFAULT_ON = true
    const val MIN_INTERVAL_MS = 5 * 60_000L
    private const val CMD_SEC = 8
    private const val LOG_FILE = "installallow-bridge.log"
    private const val LOG_MAX = 32 * 1024L

    @Volatile private var lastAt = 0L
    @Volatile private var lastPackages: Set<String> = emptySet()
    @Volatile private var lastLogged = ""
    private val running = AtomicBoolean(false)
    private val gate = ReentrantLock()
    /** Выданное этим процессом: система пишет appops.xml секунд через десять, до того в файле ещё прежнее. Под [gate]. */
    private val granted = HashSet<Candidate>()

    data class Candidate(val pkg: String, val uid: Int)

    fun isEnabled(ctx: Context): Boolean {
        val p = ctx.applicationContext.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        return InstallAutoPolicy.enabledFrom(if (p.contains(PREF_KEY)) p.getBoolean(PREF_KEY, DEFAULT_ON) else null)
    }

    /** Сторонние приложения с REQUEST_INSTALL_PACKAGES, только uid >= 10000 (не системный uid 1000). */
    fun candidates(ctx: Context): List<Candidate> {
        @Suppress("DEPRECATION")
        val installed = runCatching { ctx.packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS) }
            .getOrElse { emptyList() }
        // Системный сосед по uid: смена appop убила бы и его.
        val system = installed.mapNotNull { it.applicationInfo }.filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }.groupBy({ it.uid }, { it.packageName })
        val pkgs = installed.mapNotNull { p ->
            val requested = p.requestedPermissions?.contains(PERMISSION) == true
            val ai = p.applicationInfo
            val userApp = ai != null && ((ai.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0)
            @Suppress("DEPRECATION")
            val alone = ai != null && InstallAutoPolicy.grantable(ai.uid, p.sharedUserId) && system[ai.uid].orEmpty().all { it == p.packageName }
            if (requested && userApp && alone) Candidate(p.packageName, ai!!.uid) else null
        }
        val names = InstallAutoPlan.candidates(pkgs.map { it.pkg }, ctx.packageName).toSet()
        return pkgs.filter { it.pkg in names }.distinctBy { it.pkg }.sortedBy { it.pkg }
    }

    /** Выполняет недостающие разрешения. [force] снимает 5-минутный троттлинг (boot/UI). */
    fun ensure(
        ctx: Context,
        reason: String,
        adbShell: AdbShell? = null,
        adb: Adb? = null,
        deadline: Deadline = Deadline.NONE,
        force: Boolean = false
    ): String? {
        val app = ctx.applicationContext
        if (!isEnabled(app) || !isMainProcess(app)) return null
        if (!gate.tryLock()) return null
        try {
            if (deadline.expired) return null
            val pkgs = candidates(app)
            val now = SystemClock.elapsedRealtime()
            val same = pkgs.map { it.pkg }.toSet() == lastPackages
            if (!force && InstallAutoPolicy.throttled(same, now - lastAt, MIN_INTERVAL_MS)) return null
            lastAt = now
            lastPackages = pkgs.map { it.pkg }.toSet()

            if (pkgs.isEmpty()) {
                val line = "auto($reason): приложений с REQUEST_INSTALL_PACKAGES (uid>=10000) нет"
                record(app, reason, line)
                return line
            }

            val shell = adbShell ?: AdbShell(app)
            try {
                val a = adb ?: shell.ensureAdb(deadline)
                val read0 = runCatching { a.shell("cat /data/system/appops.xml 2>/dev/null") }.getOrNull()
                val xml = SelfGrantPlan.completeXml(
                    (read0?.exitCode ?: -1) to (read0?.output.orEmpty()), "app-ops"
                )
                if (xml == null) {
                    val line = "auto($reason): appops.xml не прочитан — права не меняю (ошибок не делаю)"
                    record(app, reason, line)
                    return line
                }
                val user = PermissionManager.currentUser(a)
                val allowed = ArrayList<String>()
                val denied = ArrayList<String>()
                val missing = ArrayList<Candidate>()
                for (c in pkgs) when (InstallAutoPolicy.stateInXml(xml, c.pkg, c.uid)) {
                    InstallAutoPolicy.State.ALLOWED -> allowed += c.pkg
                    // Запретили уже после нашей выдачи — в файле запрет, и он главнее.
                    InstallAutoPolicy.State.DENIED -> denied += c.pkg
                    InstallAutoPolicy.State.UNSET -> if (c in granted) allowed += c.pkg else missing += c
                }
                val kept = if (denied.isEmpty()) "" else "; запрещено в настройках, не трогаю: ${denied.joinToString(", ")}"
                if (missing.isEmpty()) {
                    val line = "auto($reason): уже разрешено ${allowed.size} [${allowed.joinToString(", ")}]$kept"
                    record(app, reason, line)
                    return line
                }
                val ok = ArrayList<String>()
                val failed = ArrayList<String>()
                for (c in missing) {
                    if (!isEnabled(app)) {
                        failed += "${c.pkg}: тумблер выключен"
                        continue
                    }
                    if (deadline.expired) {
                        failed += "${c.pkg}: срок вышел"
                        continue
                    }
                    val cmd = PermExec.wrap(InstallAutoPlan.command(c.pkg, user), CMD_SEC)
                    val r = runCatching { a.shell(cmd) }.getOrNull()
                    if (r != null && PermExec.classify(r.exitCode, r.output) == PermExec.Outcome.OK) {
                        ok += c.pkg
                        granted += c
                    } else failed += "${c.pkg}: ${r?.output?.trim()?.take(80)?.ifBlank { "exit ${r.exitCode}" } ?: "нет ответа ADB"}"
                }
                // Свежий файл — только подтверждение: allow система допишет в него позже, и его отсутствие здесь не ошибка.
                val read1 = if (ok.isEmpty()) null else runCatching { a.shell("cat /data/system/appops.xml 2>/dev/null") }.getOrNull()
                val xml1 = SelfGrantPlan.completeXml((read1?.exitCode ?: -1) to (read1?.output.orEmpty()), "app-ops")
                val waiting = missing.filter { it.pkg in ok && (xml1 == null || InstallAutoPolicy.stateInXml(xml1, it.pkg, it.uid) != InstallAutoPolicy.State.ALLOWED) }
                val line = buildString {
                    append("auto($reason): разрешено ${ok.size}")
                    if (ok.isNotEmpty()) append(" [${ok.joinToString(", ")}]")
                    if (waiting.isNotEmpty()) append(", на диске пока нет: ${waiting.joinToString(", ") { it.pkg }}")
                    if (allowed.isNotEmpty()) append("; уже было ${allowed.size}")
                    append(kept)
                    if (failed.isNotEmpty()) append("; ошибки: ${failed.joinToString("; ")}")
                }
                record(app, reason, line)
                return line
            } catch (t: Throwable) {
                val line = "auto($reason): ошибка - ${t.message ?: t.javaClass.simpleName}"
                record(app, reason, line)
                return line
            } finally {
                if (adbShell == null) runCatching { shell.close() }
            }
        } finally {
            gate.unlock()
        }
    }

    fun ensureAsync(ctx: Context, reason: String, force: Boolean = false) {
        val app = ctx.applicationContext
        if (!isEnabled(app) || !isMainProcess(app)) return
        if (!InstallAutoPolicy.shouldEnsure(true, running.get(), force || PowerGate.screenOnFlow.value)) return
        if (!running.compareAndSet(false, true)) return
        thread(name = "evodeck-install-auto", isDaemon = true) {
            try {
                ensure(app, reason, deadline = Deadline.after(20_000L), force = force)
            } finally {
                running.set(false)
            }
        }
    }

    /** Тумблер в UI: включение сразу пытается выдать недостающие права. */
    fun apply(ctx: Context, on: Boolean): String {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit().putBoolean(PREF_KEY, on).apply()
        if (!on) {
            record(app, "ui", "автоматическое разрешение выключено; уже выданные права остаются")
            return "Автоматическое разрешение выключено"
        }
        return ensure(app, "ui", deadline = Deadline.after(20_000L), force = true) ?: "уже выполняется"
    }

    private fun record(app: Context, reason: String, msg: String) {
        val full = "auto[$reason] $msg"
        log(app, full)
        if (full != lastLogged) {
            lastLogged = full
            Journal.line("установка обновлений: $full")
        }
    }

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, LOG_FILE)
            if (f.length() > LOG_MAX) f.writeText("")
            f.appendText("${System.currentTimeMillis()} [evo-installallow] $msg\n")
        }
    }

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }
}

/** Чистые правила [InstallAutoGrant] (JVM-тесты). */
object InstallAutoPlan {

    /** Кандидаты: только безопасные имена, не сам EvoDeck. */
    fun candidates(packages: Collection<String>, self: String): List<String> =
        packages.asSequence().map { it.trim() }.filter { it.isNotEmpty() && it != self && PermExec.safeToken(it) }
            .distinct().sorted().toList()

    /** Команда выдачи appop (выполняется только для uid >= 10000 и не уже разрешённых). */
    fun command(pkg: String, user: Int): String =
        "appops set --user $user $pkg ${InstallAutoGrant.OP} allow"
}

/** Тайминги и значение по умолчанию для [InstallAutoGrant] (JVM-тесты). */
object InstallAutoPolicy {

    fun enabledFrom(stored: Boolean?): Boolean = stored ?: InstallAutoGrant.DEFAULT_ON

    /**
     * Системный общий uid 1000 (android.uid.system) и прочие < 10000 — не трогаем, у любого пользователя: 1001000 — тот же 1000.
     * Общий системный uid бывает и больше (`android.uid.shared` у контактов и медиа), поэтому смотрим и на его имя.
     */
    fun grantable(uid: Int, sharedUserId: String? = null): Boolean =
        uid % PER_USER >= 10_000 && sharedUserId?.startsWith("android.") != true

    private const val PER_USER = 100_000

    enum class State { ALLOWED, DENIED, UNSET }

    /** Режим [InstallAutoGrant.OP] по целому `appops.xml`; режим всего uid важнее режима пакета. */
    fun stateInXml(xml: String, pkg: String, uid: Int): State =
        when (PermExec.appOpModesFromXml(xml, pkg, uid, listOf(InstallAutoGrant.OP))?.get(InstallAutoGrant.OP)) {
            "allow" -> State.ALLOWED
            "ignore", "deny" -> State.DENIED
            else -> State.UNSET
        }

    fun shouldEnsure(enabled: Boolean, running: Boolean, screenOn: Boolean): Boolean =
        enabled && screenOn && !running

    /** Не трогать ADB, если состав приложений не менялся в пределах интервала. */
    fun throttled(samePackages: Boolean, sinceMs: Long, intervalMs: Long): Boolean =
        samePackages && sinceMs in 0 until intervalMs
}
