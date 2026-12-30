package com.evolute.evodeck.core.perm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.BootLog
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.MediaListenerService
import com.evolute.evodeck.core.navi.NaviAccessibilityService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Само-выдача прав EvoDeck через root-ADB (docs/SELF-GRANT.md).
 *
 * Только пакет EvoDeck (`ctx.packageName`) — чужим приложениям ничего не выдаём.
 * Что делается (идемпотентно, уже выданное не трогается):
 *  1. runtime-разрешения из манифеста с protectionLevel=dangerous — `pm grant`;
 *  2. appops: SYSTEM_ALERT_WINDOW (нужен для автооткрытия без ADB, см. SelfLaunch),
 *     POST_NOTIFICATION — только API 33+ (на Android 11 такого op нет);
 *  3. accessibility-сервис EvoDeck NaviAccessibilityService (камеры/ограничения Навигатора
 *     для виджета и приборки) — дописываем в `enabled_accessibility_services`, чужие записи сохраняем;
 *  4. NotificationListener EvoDeck MediaListenerService (медиа-виджет) — `cmd notification allow_listener`.
 *
 * Без ADB — тихий пропуск с записью причины. Исключения наружу не выходят.
 * Вызывать вне UI-потока.
 */
object SelfGrant {

    enum class Outcome {
        GRANTED, ALREADY, FAILED, SKIPPED,
        /** Записано или уже было, но фактическое состояние прочитать не удалось. */
        UNCONFIRMED
    }

    data class Step(val key: String, val outcome: Outcome, val detail: String = "")

    data class Result(val steps: List<Step>) {
        val granted: Int get() = steps.count { it.outcome == Outcome.GRANTED }
        val already: Int get() = steps.count { it.outcome == Outcome.ALREADY }
        val failed: Int get() = steps.count { it.outcome == Outcome.FAILED }
        val skipped: Int get() = steps.count { it.outcome == Outcome.SKIPPED }
        val unconfirmed: Int get() = steps.count { it.outcome == Outcome.UNCONFIRMED }

        fun summary(): String = SelfGrantPlan.summary(steps)
    }

    /** Повтор не чаще раза в 10 минут на процесс (старт Dashboard + boot не дублируют работу). */
    const val MIN_INTERVAL_MS = 10 * 60_000L

    private const val A11Y = "enabled_accessibility_services"

    private val running = AtomicBoolean(false)
    private val throttle = SelfGrantThrottle(MIN_INTERVAL_MS)

    /**
     * @param adb root-ADB или null (нет моста — пропуск с записью в журнал)
     * @param reason "boot" / "start" — для журнала
     * @param force игнорировать [MIN_INTERVAL_MS]
     * @return null, если запуск пропущен (уже идёт или недавно был)
     */
    fun run(ctx: Context, adb: Adb?, reason: String, force: Boolean = false): Result? {
        val now = SystemClock.elapsedRealtime()
        if (!force && !throttle.allowed(now)) return null
        if (!running.compareAndSet(false, true)) return null
        try {
            // Без ADB ничего не выдавали: интервал не тратим, иначе неудачный boot запер бы выдачу.
            if (adb != null) throttle.ran(now)
            val result = if (adb == null) {
                Result(listOf(Step("adb", Outcome.SKIPPED, "нет root ADB — права не выданы")))
            } else {
                runCatching { doRun(ctx, adb) }.getOrElse {
                    Result(listOf(Step("self-grant", Outcome.FAILED, it.message ?: it.javaClass.simpleName)))
                }
            }
            log(ctx, reason, result)
            return result
        } finally {
            running.set(false)
        }
    }

    private fun log(ctx: Context, reason: String, r: Result) {
        val head = "self-grant[$reason]: ${r.summary()}"
        Journal.line(head)
        for (s in r.steps) {
            if (s.outcome != Outcome.ALREADY) {
                Journal.line("  ${s.outcome.name.lowercase()} ${s.key}${if (s.detail.isNotBlank()) ": ${s.detail}" else ""}")
            }
        }
        // boots.log — постоянный файл: видно и после перезапуска процесса.
        if (reason == "boot" || r.failed > 0 || r.granted > 0 || r.unconfirmed > 0) BootLog.record(ctx, head)
    }

    @Suppress("DEPRECATION")
    private fun doRun(ctx: Context, adb: Adb): Result {
        val pkg = ctx.packageName
        val pm = ctx.packageManager
        val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        val requested = info.requestedPermissions?.filter { it.isNotBlank() }?.distinct() ?: emptyList()
        val protection = HashMap<String, Int?>()
        for (name in requested) {
            protection[name] = runCatching { pm.getPermissionInfo(name, 0) }.getOrNull()
                ?.let { it.protectionLevel and Perms.PROTECTION_MASK }
        }
        val sdk = Build.VERSION.SDK_INT
        val user = PermissionManager.currentUser(adb)
        val steps = ArrayList<Step>()
        // Один быстрый dumpsys на всё: runtime-права и WRITE_SECURE_SETTINGS.
        val dump = sh(adb, "dumpsys package $pkg")
        val state = if (dump.first == 0) Perms.parseDumpsysPermissions(dump.second, user) else emptyMap()

        // 1. runtime
        val runtime = SelfGrantPlan.runtimePerms(requested, protection, sdk)
        if (runtime.isNotEmpty()) {
            for (perm in Perms.orderRuntime(runtime)) {
                steps += if (state[perm] == true) {
                    Step(perm, Outcome.ALREADY)
                } else {
                    val r = sh(adb, "pm grant --user $user $pkg $perm")
                    SelfGrantPlan.outcomeOf(r.first, r.second)
                        .let { Step(perm, it, if (it == Outcome.FAILED) SelfGrantPlan.firstLine(r.second) else "") }
                }
            }
        }

        // 1b. WRITE_SECURE_SETTINGS (signature|privileged|development): нужен для
        // автовключения adb_enabled при загрузке (AdbAutoEnable). pm grant работает по root-ADB.
        if ("android.permission.WRITE_SECURE_SETTINGS" in requested) {
            val already = dump.first == 0 &&
                Regex("""android\.permission\.WRITE_SECURE_SETTINGS:\s*granted=true""")
                    .containsMatchIn(dump.second)
            steps += if (already) {
                Step("WRITE_SECURE_SETTINGS", Outcome.ALREADY)
            } else {
                val r = sh(adb, "pm grant --user $user $pkg android.permission.WRITE_SECURE_SETTINGS")
                if (r.first == 0) Step("WRITE_SECURE_SETTINGS", Outcome.GRANTED)
                else Step("WRITE_SECURE_SETTINGS", Outcome.FAILED, SelfGrantPlan.firstLine(r.second))
            }
        }

        // 2. appops
        val ops = SelfGrantPlan.appOps(requested, sdk)
        if (ops.isNotEmpty()) {
            // На F515 `appops get` висит минутами (20.12.2026); читаем appops.xml напрямую.
            val xml = SelfGrantPlan.completeXml(sh(adb, "cat /data/system/appops.xml 2>/dev/null"), "app-ops")
            val modes: Map<String, String>? = if (xml != null) {
                ops.associateWith { op ->
                    val ok = SelfGrantPlan.appOpsAllowedFromXml(xml, pkg, SelfGrantPlan.appOpNumber(op))
                    if (ok == true) "allow" else "deny"
                }
            } else {
                val get = sh(adb, "appops get --user $user $pkg")
                if (get.first == 0) Perms.parseAppOps(get.second) else null
            }
            for (op in ops) {
                steps += if (modes?.get(op) == "allow") {
                    Step(op, Outcome.ALREADY)
                } else {
                    val r = sh(adb, "appops set --user $user $pkg $op allow")
                    val o = SelfGrantPlan.outcomeOf(r.first, r.second)
                    val verified = if (o == Outcome.GRANTED) true else verifyAppOp(adb, pkg, op)
                    Step(
                        op,
                        if (verified) Outcome.GRANTED else Outcome.FAILED,
                        if (verified) "" else SelfGrantPlan.firstLine(r.second)
                    )
                }
            }
        }

        // 3. accessibility (только сервис EvoDeck, чужие записи сохраняются)
        steps += enableA11y(pkg, NaviAccessibilityService::class.java.name, user) { sh(adb, it) }

        // 4. notification listener (только EvoDeck)
        steps += enableListener(adb, pkg, MediaListenerService::class.java.name, user)

        return Result(steps)
    }

    /** [run] — команда root-ADB → (код, вывод); параметр ради JVM-теста. */
    internal fun enableA11y(pkg: String, cls: String, user: Int, run: (String) -> Pair<Int, String>): Step {
        val key = "a11y:${cls.substringAfterLast('.')}"
        // Список не прочитан — не пишем вовсе: запись одной нашей службы стёрла бы чужие.
        val curVal = readSecure(user, A11Y, run)
            ?: return Step(key, Outcome.UNCONFIRMED, "список служб не прочитан — не меняем")
        val merged = SelfGrantPlan.mergeComponent(curVal, pkg, cls)
        val on = readSecure(user, "accessibility_enabled", run)?.trim() == "1"
        if (merged == null && on) return Step(key, Outcome.ALREADY)
        var put: Pair<Int, String>? = null
        if (merged != null) {
            if (!SelfGrantPlan.safeForShell(merged)) {
                return Step(key, Outcome.FAILED, "небезопасное значение списка служб")
            }
            put = run("settings put secure $A11Y '$merged'")
        }
        if (!on) run("settings put secure accessibility_enabled 1")
        // Итог — по факту. Живое значение точнее: XML провайдер дописывает с задержкой, а
        // `settings put` на F515 может применить значение и зависнуть на выходе.
        val live = run("settings get secure $A11Y").takeIf { it.first == 0 }?.second
        if (SelfGrantPlan.containsComponent(live, pkg, cls)) return Step(key, Outcome.GRANTED)
        val xml = readSecure(user, A11Y, run)
        if (SelfGrantPlan.containsComponent(xml, pkg, cls)) return Step(key, Outcome.GRANTED)
        val why = put?.let { SelfGrantPlan.outcomeOf(it.first, it.second) }
            ?.takeIf { it == Outcome.FAILED }?.let { SelfGrantPlan.firstLine(put.second) }
        return when {
            live != null -> Step(key, Outcome.FAILED, why ?: "служба не появилась в списке")
            else -> Step(key, Outcome.UNCONFIRMED, why ?: "не подтверждено: настройка не прочитана")
        }
    }

    /** Что система знает о службе Навигатора; только чтение. */
    internal fun naviA11yState(ctx: Context, adb: Adb): A11yRebind.Sys {
        val r = sh(adb, "dumpsys accessibility")
        if (r.first != 0) return A11yRebind.Sys.UNKNOWN
        return A11yRebind.parse(r.second, ctx.packageName, NaviAccessibilityService::class.java.name, label(ctx), user())
    }

    /**
     * Переключить только запись EvoDeck в списке служб доступности ([A11yRebind]); [restoreOnly] — вернуть запись, убранную оборванным
     * переключением. null — идёт [run]: два писателя одного списка затёрли бы друг друга.
     */
    internal fun rebindNaviA11y(ctx: Context, adb: Adb, restoreOnly: Boolean, mark: (Boolean) -> Unit): Step? {
        if (!running.compareAndSet(false, true)) return null
        try {
            val pkg = ctx.packageName
            val cls = NaviAccessibilityService::class.java.name
            val pause: (Long) -> Unit = { SystemClock.sleep(it) }
            return if (restoreOnly) A11yRebind.restore(pkg, cls, null, pause, mark) { sh(adb, it) }
            else A11yRebind.rebind(pkg, cls, pause, mark) { sh(adb, it) }
        } finally {
            running.set(false)
        }
    }

    private fun user(): Int = android.os.Process.myUid() / 100_000

    private fun label(ctx: Context): String =
        runCatching { ctx.applicationInfo.loadLabel(ctx.packageManager).toString() }.getOrDefault("")

    private fun enableListener(adb: Adb, pkg: String, cls: String, user: Int): Step {
        val key = "listener:${cls.substringAfterLast('.')}"
        val run: (String) -> Pair<Int, String> = { sh(adb, it) }
        val cur = readSecure(user, "enabled_notification_listeners", run)
        if (cur != null && SelfGrantPlan.containsComponent(cur, pkg, cls)) {
            return Step(key, Outcome.ALREADY)
        }
        val r = sh(adb, "cmd notification allow_listener $pkg/$cls $user")
        val o = SelfGrantPlan.outcomeOf(r.first, r.second)
        val verified = o == Outcome.GRANTED ||
            SelfGrantPlan.containsComponent(readSecure(user, "enabled_notification_listeners", run), pkg, cls)
        return Step(key, if (verified) Outcome.GRANTED else Outcome.FAILED,
            if (verified) "" else SelfGrantPlan.firstLine(r.second))
    }

    /**
     * Быстрое чтение settings_secure.xml (root); файл не прочитан целиком — обычный `settings get`.
     * "" — ключа нет; null — значение неизвестно (писать поверх него нельзя).
     */
    internal fun readSecure(user: Int, key: String, run: (String) -> Pair<Int, String>): String? {
        val xml = SelfGrantPlan.completeXml(run("cat /data/system/users/$user/settings_secure.xml 2>/dev/null"), "settings")
        if (xml != null) return SelfGrantPlan.secureSettingFromXml(xml, key) ?: ""
        val r = run("settings get secure $key")
        if (r.first != 0) return null
        return r.second.trim().let { if (it == "null") "" else it }
    }

    private fun verifyAppOp(adb: Adb, pkg: String, op: String): Boolean {
        val num = SelfGrantPlan.appOpNumber(op)
        repeat(2) { attempt ->
            val xml = SelfGrantPlan.completeXml(sh(adb, "cat /data/system/appops.xml 2>/dev/null"), "app-ops")
            if (xml != null && SelfGrantPlan.appOpsAllowedFromXml(xml, pkg, num) == true) return true
            if (attempt == 0) runCatching { Thread.sleep(150) }
        }
        return false
    }

    private fun sh(adb: Adb, cmd: String): Pair<Int, String> = try {
        // На F515 `pm grant`/`appops get|set`/`settings get` из su-домена под Enforcing
        // зависают навсегда; PermExec.wrap запускает binder-команды через `runcon shell`.
        val r = adb.shell(PermExec.wrap(cmd, 8))
        r.exitCode to r.output
    } catch (t: Throwable) {
        -1 to (t.message ?: t.javaClass.simpleName)
    }
}

/** Не чаще раза в [intervalMs]; время — монотонное (настенные часы ГУ прыгают после загрузки). */
internal class SelfGrantThrottle(private val intervalMs: Long) {
    private var lastAt: Long? = null

    @Synchronized
    fun allowed(nowMs: Long): Boolean = lastAt.let { it == null || nowMs - it >= intervalMs }

    /** Выдача реально выполнялась (был ADB). */
    @Synchronized
    fun ran(nowMs: Long) {
        lastAt = nowMs
    }
}

/** Чистая логика само-выдачи: без Android SDK, покрыта тестами. */
internal object SelfGrantPlan {

    const val SAW = "android.permission.SYSTEM_ALERT_WINDOW"
    const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

    /** Специальные (appops) — не runtime, через `pm grant` не выдаются. */
    private val SPECIAL = setOf(
        SAW,
        "android.permission.WRITE_SETTINGS",
        "android.permission.REQUEST_INSTALL_PACKAGES",
        "android.permission.MANAGE_EXTERNAL_STORAGE",
        "android.permission.PACKAGE_USAGE_STATS"
    )

    /** Только dangerous, существующие в системе и доступные на этом API; signature/normal — нет. */
    fun runtimePerms(requested: Collection<String>, protection: Map<String, Int?>, sdk: Int): List<String> =
        Perms.filterPlan(requested, protection, sdk, SPECIAL)
            .filter { it.state == PermissionManager.State.UNKNOWN }
            .map { it.permission }

    fun appOps(requested: Collection<String>, sdk: Int): List<String> {
        val out = ArrayList<String>()
        if (SAW in requested) out += "SYSTEM_ALERT_WINDOW"
        if (POST_NOTIFICATIONS in requested && sdk >= 33) out += "POST_NOTIFICATION"
        return out
    }

    /** `settings get` возвращает строку "null", если ключ не задан. */
    fun entries(flat: String?): List<String> {
        val t = flat?.trim().orEmpty()
        if (t.isEmpty() || t == "null") return emptyList()
        return t.split(':').map { it.trim() }.filter { it.isNotEmpty() }
    }

    /** Сравнение с учётом короткой формы `pkg/.Cls`. */
    fun containsComponent(flat: String?, pkg: String, cls: String): Boolean =
        entries(flat).any { normalize(it) == "$pkg/$cls" }

    /** Новое значение списка с добавленным `pkg/cls`, либо null, если уже есть. Чужие записи не меняются. */
    fun mergeComponent(flat: String?, pkg: String, cls: String): String? {
        if (containsComponent(flat, pkg, cls)) return null
        return (entries(flat) + "$pkg/$cls").joinToString(":")
    }

    /** Список без `pkg/cls` (в любой из двух форм записи); остальное — как было. */
    fun removeComponent(flat: String?, pkg: String, cls: String): String =
        entries(flat).filterNot { normalize(it) == "$pkg/$cls" }.joinToString(":")

    private fun normalize(entry: String): String {
        val i = entry.indexOf('/')
        if (i <= 0) return entry
        val p = entry.substring(0, i)
        val c = entry.substring(i + 1)
        return if (c.startsWith(".")) "$p/$p$c" else entry
    }

    /** Значение будет в одинарных кавычках shell: кавычек и переводов строк быть не должно. */
    fun safeForShell(v: String): Boolean = v.none { it == '\'' || it == '\n' || it == '\r' }

    /** Номер appops в `appops.xml` (AOSP AppOpsManager). */
    fun appOpNumber(op: String): String = when (op) {
        "SYSTEM_ALERT_WINDOW" -> "24"
        "POST_NOTIFICATION" -> "11"
        else -> ""
    }

    /**
     * `appops.xml`: разрешён ли пакету op (`<op n="24" m="0">` — allow).
     * null — файл/пакет/op не найден (нужен запасной путь через `appops get`).
     */
    fun appOpsAllowedFromXml(xml: String, pkg: String, opNumber: String): Boolean? {
        if (opNumber.isEmpty()) return null
        val start = xml.indexOf("<pkg n=\"$pkg\">")
        if (start < 0) return null
        val end = xml.indexOf("</pkg>", start).let { if (it < 0) xml.length else it }
        val block = xml.substring(start, end)
        val m = Regex("""<op n="$opNumber"(?:\s+m="(\d+)")?""").find(block) ?: return null
        return m.groupValues[1] == "0"
    }

    /**
     * Вывод `cat` системного XML, только если файл прочитан целиком: rc=0 и закрывающий тег [root].
     * Обрезанный файл (cat убит по сроку) не отличить от «ключа нет», поэтому для него null.
     */
    fun completeXml(r: Pair<Int, String>, root: String): String? =
        r.second.takeIf { r.first == 0 && it.contains("<$root") && it.trimEnd().endsWith("</$root>") }

    /** `settings_secure.xml`: значение `<setting ... name="key" ... value="..."/>`; null — ключа нет. */
    fun secureSettingFromXml(xml: String, key: String): String? {
        val pattern = "<setting\\b[^>]*\\bname=\"" + Regex.escape(key) + "\"[^>]*\\bvalue=\"([^\"]*)\""
        val m = Regex(pattern).find(xml) ?: return null
        return m.groupValues[1]
            .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")
    }

    fun outcomeOf(exit: Int, output: String): SelfGrant.Outcome {
        val t = output.lowercase()
        return if (exit == 0 && !t.contains("exception") && !t.contains("error") &&
            !t.contains("security") && !t.contains("unknown")
        ) SelfGrant.Outcome.GRANTED else SelfGrant.Outcome.FAILED
    }

    fun firstLine(out: String): String =
        out.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }?.take(160) ?: "exit != 0"

    fun summary(steps: List<SelfGrant.Step>): String {
        val g = steps.count { it.outcome == SelfGrant.Outcome.GRANTED }
        val a = steps.count { it.outcome == SelfGrant.Outcome.ALREADY }
        val f = steps.count { it.outcome == SelfGrant.Outcome.FAILED }
        val s = steps.count { it.outcome == SelfGrant.Outcome.SKIPPED }
        val u = steps.count { it.outcome == SelfGrant.Outcome.UNCONFIRMED }
        return "выдано $g, уже было $a, ошибок $f, пропущено $s" + if (u > 0) ", не подтверждено $u" else ""
    }
}
