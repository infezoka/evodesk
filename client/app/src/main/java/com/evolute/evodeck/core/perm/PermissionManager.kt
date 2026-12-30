package com.evolute.evodeck.core.perm

import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.evolute.evodeck.core.Adb
import org.json.JSONObject
import java.io.File

/**
 * Выдача и откат разрешений стороннему приложению через локальный ADB.
 *
 * Заменяет старый `DashboardActivity.grantPermissions`, где команды шли «вслепую»:
 * без проверки кода возврата, без снимка состояния и с безусловным тостом об успехе.
 *
 * Принципы:
 *  - план строится по манифесту ([plan]): только объявленные приложением разрешения;
 *  - runtime выдаём только `dangerous`, спец-доступы (appops) — только объявленные;
 *  - итог [grant]/[revoke] считается по повторному снимку устройства ([snapshot]),
 *    а не по коду возврата команд — ложного «выдано» быть не может;
 *  - перед первой выдачей сохраняется baseline в `filesDir/perm/<pkg>.json`,
 *    [revoke] возвращает только то, что изменили мы;
 *  - `force-stop`/`monkey`/`deviceidle` по умолчанию не вызываются.
 *
 * Потокобезопасности нет: вызывать из одного IO-потока (оркестратор).
 * [plan] бросает `PackageManager.NameNotFoundException`, если пакет не установлен.
 */
object PermissionManager {

    enum class Kind { RUNTIME, APPOP, IDLE }

    enum class State { GRANTED, DENIED, SKIPPED, UNKNOWN }

    data class Item(
        /** "android.permission.CAMERA" для runtime или имя appop: "MANAGE_EXTERNAL_STORAGE". */
        val key: String,
        val title: String,
        val kind: Kind,
        /** Приложение реально запрашивает это разрешение (объявлено в манифесте). */
        val requested: Boolean,
        val state: State,
        /** Причина SKIPPED или текст ошибки команды. */
        val detail: String = "",
        /** GRANTED ещё до нас: команду не запускали. */
        val already: Boolean = false
    )

    data class Report(
        val pkg: String,
        val user: Int,
        val items: List<Item>,
        /** Выдано сейчас (без «уже было»). */
        val granted: Int,
        val skipped: Int,
        val failures: Int,
        /** Было выдано до нас. */
        val already: Int = 0,
        /** Команда зависла/не выполнена, а состояние прочитать не удалось. */
        val unconfirmed: Int = 0
    ) {
        val ok: Boolean get() = failures == 0

        fun summary(): String = buildString {
            append("выдано ").append(granted)
            if (already > 0) append(", уже было ").append(already)
            append(", пропущено ").append(skipped)
            append(", ошибок ").append(failures)
            if (unconfirmed > 0) append(", не подтверждено ").append(unconfirmed)
        }
    }

    /** Ключ служебного пункта deviceidle в плане и снимке. */
    const val KEY_IDLE = "deviceidle"

    // ---------------------------------------------------------------- план

    /** Спец-доступ: объявленное разрешение -> appops-операция. */
    private class Special(
        val permission: String,
        val op: String,
        val title: String,
        /** Строковое имя op для AppOpsManager (живая проверка без shell). */
        val opStr: String,
        val minSdk: Int = 23
    )

    private val SPECIALS = listOf(
        Special(
            "android.permission.SYSTEM_ALERT_WINDOW", "SYSTEM_ALERT_WINDOW",
            "Поверх других приложений", "android:system_alert_window"
        ),
        Special(
            "android.permission.WRITE_SETTINGS", "WRITE_SETTINGS",
            "Изменение системных настроек", "android:write_settings"
        ),
        Special(
            "android.permission.REQUEST_INSTALL_PACKAGES", "REQUEST_INSTALL_PACKAGES",
            "Установка приложений", "android:request_install_packages"
        ),
        Special(
            "android.permission.MANAGE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE",
            "Доступ ко всем файлам", "android:manage_external_storage", minSdk = 30
        ),
        Special(
            "android.permission.PACKAGE_USAGE_STATS", "GET_USAGE_STATS",
            "Статистика использования", "android:get_usage_stats"
        )
    )

    private val SPECIAL_PERMISSIONS: Set<String> = SPECIALS.map { it.permission }.toSet()

    /**
     * Что приложение реально просит и что из этого имеет смысл выдавать.
     * Порядок: однотипные runtime по алфавиту (порядок выдачи задаёт [grant]),
     * затем appops, затем отдельный пункт deviceidle.
     */
    @Suppress("DEPRECATION")
    fun plan(ctx: Context, pkg: String): List<Item> {
        val pm = ctx.packageManager
        val info = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        val requested = info.requestedPermissions
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?: emptyList()
        val requestedSet = requested.toSet()
        val sdk = Build.VERSION.SDK_INT

        // protectionLevel по каждому объявленному разрешению; null — система такого не знает.
        val protection = HashMap<String, Int?>()
        for (name in requested) {
            val pi = runCatching { pm.getPermissionInfo(name, 0) }.getOrNull()
            protection[name] = pi?.let { it.protectionLevel and Perms.PROTECTION_MASK }
        }

        val items = ArrayList<Item>()

        for (d in Perms.filterPlan(requested, protection, sdk, SPECIAL_PERMISSIONS)) {
            items += Item(d.permission, titleOf(d.permission), Kind.RUNTIME, true, d.state, d.detail)
        }

        for (sp in SPECIALS) {
            if (sp.permission !in requestedSet) continue
            val tooOld = sdk < sp.minSdk
            items += Item(
                key = sp.op,
                title = sp.title,
                kind = Kind.APPOP,
                requested = true,
                state = if (tooOld) State.SKIPPED else State.UNKNOWN,
                detail = if (tooOld) "нужно API ${sp.minSdk}" else ""
            )
        }

        // deviceidle — не разрешение, но часть «не усыплять». По умолчанию не трогаем.
        items += Item(
            key = KEY_IDLE,
            title = "Не усыплять (deviceidle whitelist)",
            kind = Kind.IDLE,
            requested = false,
            state = State.UNKNOWN,
            detail = "по умолчанию не трогаем (нужен keepAwake)"
        )

        return items
    }

    // -------------------------------------------------------------- снимок

    /**
     * Фактическое состояние: runtime-разрешения текущего пользователя, appops и
     * whitelist deviceidle. Отсутствие ключа означает UNKNOWN.
     * Все команды — с таймаутом (на F515 `appops get`/`am` могут висеть минутами).
     */
    fun snapshot(adb: Adb, pkg: String): Map<String, State> {
        val s = readState(null, adb, pkg, emptyList(), currentUser(adb), needAppOps = true, needIdle = true)
        val out = LinkedHashMap<String, State>()
        for ((k, v) in s.runtime) out[k] = if (v) State.GRANTED else State.DENIED
        for ((k, v) in s.appOps) out[k] = Perms.appOpState(v)
        s.idle?.let { out[KEY_IDLE] = if (it) State.GRANTED else State.DENIED }
        return out
    }

    /** Строка журнала: «Разрешения <pkg> (действие): выдано N, уже M, ошибок K». */
    fun journalLine(action: String, report: Report): String = PermExec.journalLine(action, report)

    /** Текущий пользователь Android (`am get-current-user`, таймаут 5 с); при ошибке — 0. */
    fun currentUser(adb: Adb): Int {
        val r = sh(adb, "am get-current-user", 5)
        if (r.first != 0) return 0
        return Perms.parseCurrentUser(r.second)
    }

    // --------------------------------------------------------------- выдача

    /**
     * Выдать разрешения из [plan].
     *
     * Порядок: FINE/COARSE + остальные runtime (параллельная волна) ->
     * ACCESS_BACKGROUND_LOCATION -> appops (волна) -> deviceidle (только [keepAwake]) ->
     * перезапуск (только [restart]). Каждая команда — под `timeout -s KILL 8`, волна
     * длится ≤ 8 с, весь вызов ограничен [PermExec.TOTAL_BUDGET_MS]. Уже выданное не трогаем.
     *
     * Итог — по повторному снимку (dumpsys package / AppOpsManager / appops.xml):
     * зависшая, но применившаяся команда — успех; не применившаяся — ошибка с причиной;
     * не удалось проверить — «не подтверждено».
     *
     * @param progress короткие сообщения о ходе (вызывается из IO-потока)
     * @param only выдать только эти пункты плана ([Item.key]); null — все
     */
    fun grant(
        ctx: Context,
        adb: Adb,
        pkg: String,
        keepAwake: Boolean = false,
        restart: Boolean = false,
        only: Set<String>? = null,
        progress: ((String) -> Unit)? = null
    ): Report {
        require(PermExec.safeToken(pkg)) { "недопустимое имя пакета: $pkg" }
        val deadline = System.currentTimeMillis() + PermExec.TOTAL_BUDGET_MS
        fun timeLeft() = System.currentTimeMillis() < deadline

        val planned = plan(ctx, pkg).filter { only == null || it.key in only }
        val actionable = planned.filter {
            it.state != State.SKIPPED && !(it.kind == Kind.IDLE && !keepAwake)
        }
        val runtimeKeys = actionable.filter { it.kind == Kind.RUNTIME }.map { it.key }
        val needAppOps = actionable.any { it.kind == Kind.APPOP }

        progress?.invoke("читаю состояние…")
        val user = currentUser(adb)
        val before = readState(ctx, adb, pkg, runtimeKeys, user, needAppOps, keepAwake)

        // Снимок «до» должен быть достоверным: иначе baseline запишет пустоту,
        // и откат потом снимет разрешения, выданные пользователем до нас.
        // При выборочной выдаче baseline тоже полный: пустой runtime в нём позволил бы «Отозвать» снять чужое.
        if ((runtimeKeys.isNotEmpty() || only != null) && !before.runtimeRead) {
            throw IllegalStateException(
                "не удалось прочитать runtime-разрешения $pkg (dumpsys); выдача отменена"
            )
        }
        if (needAppOps && !before.appOpsRead) {
            throw IllegalStateException(
                "не удалось прочитать appops $pkg; выдача отменена"
            )
        }
        if (keepAwake && before.idle == null) {
            throw IllegalStateException(
                "не удалось прочитать deviceidle whitelist; выдача отменена"
            )
        }

        // Baseline — ровно один раз, до первой выдачи. Существующий не перезаписываем.
        if (actionable.isNotEmpty() && readBaseline(ctx, pkg) == null) {
            saveBaseline(
                ctx,
                Baseline(
                    pkg = pkg,
                    user = before.user,
                    runtime = before.runtime,
                    appops = before.appOps,
                    idle = before.idle,
                    createdAt = System.currentTimeMillis()
                )
            )
        }

        val expected = HashMap<String, State>()
        val outcomes = HashMap<String, Pair<PermExec.Outcome, String>>()
        val already = HashSet<String>()
        val skip = HashMap<String, String>()

        // 1. Runtime: уже выданное и fixed — не трогаем; фон — второй волной.
        val todo = ArrayList<String>()
        for (perm in Perms.orderRuntime(runtimeKeys)) {
            expected[perm] = State.GRANTED
            when {
                before.runtime[perm] == true -> already += perm
                perm in before.fixed -> skip[perm] = "системное (fixed) разрешение — менять нельзя"
                !PermExec.safeToken(perm) -> skip[perm] = "недопустимое имя разрешения"
                else -> todo += perm
            }
        }
        val waves = listOf(
            todo.filter { it != Perms.BACKGROUND_LOCATION },
            todo.filter { it == Perms.BACKGROUND_LOCATION }
        )
        for (wave in waves) {
            if (wave.isEmpty() || !timeLeft()) continue
            progress?.invoke("выдаю разрешения: ${wave.size}…")
            val res = runBatch(adb, wave.map { "pm grant --user $user $pkg $it" })
            wave.forEachIndexed { i, p -> outcomes[p] = res[i] }
        }

        // 2. appops (MANAGE_EXTERNAL_STORAGE — uid-режим --uid).
        val opTodo = ArrayList<String>()
        for (item in actionable.filter { it.kind == Kind.APPOP }) {
            expected[item.key] = State.GRANTED
            if (before.appOps[item.key] == "allow") already += item.key else opTodo += item.key
        }
        if (opTodo.isNotEmpty() && timeLeft()) {
            progress?.invoke("выдаю спец-доступы: ${opTodo.size}…")
            val res = runBatch(adb, opTodo.map { appOpsSetCmd(pkg, it, "allow", user) })
            opTodo.forEachIndexed { i, op -> outcomes[op] = res[i] }
        }

        // 3. deviceidle — только по явному флагу.
        if (keepAwake) {
            expected[KEY_IDLE] = State.GRANTED
            if (before.idle == true) {
                already += KEY_IDLE
            } else if (timeLeft()) {
                val r = sh(adb, "dumpsys deviceidle whitelist +$pkg")
                outcomes[KEY_IDLE] = PermExec.classify(r.first, r.second) to r.second
            }
        }

        // 4. Перезапуск — только по флагу; monkey не используем.
        val restartError = if (restart) restartApp(adb, pkg) else null

        // Итог — по факту, а не по коду возврата.
        progress?.invoke("проверяю…")
        val after = readState(ctx, adb, pkg, runtimeKeys, user, needAppOps, keepAwake)
        val items = ArrayList<Item>(planned.size + 1)
        for (p in planned) {
            if (p.state == State.SKIPPED && p.kind != Kind.IDLE) {
                items += p
                continue
            }
            val skipWhy = skip[p.key]
            if (skipWhy != null) {
                items += p.copy(state = State.SKIPPED, detail = skipWhy)
                expected.remove(p.key)
                continue
            }
            when (p.kind) {
                Kind.RUNTIME, Kind.APPOP -> {
                    val o = outcomes[p.key]
                    val v = PermExec.verdict(p.key in already, o?.first, o?.second ?: "", afterState(after, p))
                    items += p.copy(state = v.state, detail = v.detail, already = v.already)
                }
                Kind.IDLE -> {
                    if (!keepAwake) {
                        items += p.copy(
                            state = State.SKIPPED,
                            detail = "не запрошено (keepAwake=false)"
                        )
                    } else {
                        val o = outcomes[KEY_IDLE]
                        val st = after.idle?.let { if (it) State.GRANTED else State.DENIED }
                        val v = PermExec.verdict(KEY_IDLE in already, o?.first, o?.second ?: "", st)
                        items += p.copy(state = v.state, detail = v.detail, already = v.already)
                    }
                }
            }
        }
        if (restart) {
            expected["restart"] = State.GRANTED
            items += Item(
                key = "restart",
                title = "Перезапуск приложения",
                kind = Kind.IDLE,
                requested = true,
                state = if (restartError == null) State.GRANTED else State.DENIED,
                detail = restartError ?: ""
            )
        }

        return buildReport(pkg, after.user, items, expected)
    }

    /**
     * Состояние пункта после выдачи. appops.xml пишется с задержкой, поэтому из него
     * верим только allow; DENIED — лишь из живого источника (AppOpsManager / `appops get`).
     */
    private fun afterState(after: RawState, p: Item): State? = when (p.kind) {
        Kind.RUNTIME -> if (!after.runtimeRead) null else after.runtime[p.key]?.let {
            if (it) State.GRANTED else State.DENIED
        }
        Kind.APPOP -> {
            val mode = after.appOps[p.key]
            when {
                !after.appOpsRead -> null
                mode == "allow" -> State.GRANTED
                after.appOpsLive -> Perms.appOpState(mode ?: "default")
                else -> null
            }
        }
        Kind.IDLE -> null
    }

    // ---------------------------------------------------------------- откат

    /**
     * Отозвать только то, что изменили мы (по baseline).
     *
     * Runtime в baseline были DENIED -> `pm revoke`; appops -> вернуть baseline-режим;
     * deviceidle -> `-pkg`, только если в baseline записи не было. Без baseline
     * откат запрещён: иначе можно снять разрешения, выданные пользователем до нас.
     */
    fun revoke(ctx: Context, adb: Adb, pkg: String): Report {
        require(PermExec.safeToken(pkg)) { "недопустимое имя пакета: $pkg" }
        val baseline = readBaseline(ctx, pkg)
            ?: throw IllegalStateException(
                "нет снимка «до» для $pkg: отзыв отключён, чтобы не снять чужие разрешения"
            )
        val user = baseline.user
        // Пакет мог быть уже удалён: тогда план пуст, работаем по baseline.
        val planned = runCatching { plan(ctx, pkg) }.getOrElse { emptyList() }

        val runtimeKeys = LinkedHashSet<String>()
        planned.filter { it.kind == Kind.RUNTIME }.forEach { runtimeKeys += it.key }
        baseline.runtime.keys.let { runtimeKeys += it }
        val before = readState(ctx, adb, pkg, runtimeKeys, user, needAppOps = true, needIdle = true)

        val actions = ArrayList<Action>()
        val expected = HashMap<String, State>()

        // 1. Runtime.
        for (key in Perms.orderRuntime(runtimeKeys.toList())) {
            val title = titleOf(key)
            val now = before.runtime[key]
            val was = baseline.runtime[key]
            when {
                now != true -> actions += Action(
                    Item(key, title, Kind.RUNTIME, true, State.SKIPPED, "сейчас не выдано"),
                    skip = true
                )
                was == true -> actions += Action(
                    Item(key, title, Kind.RUNTIME, true, State.GRANTED, "было выдано до нас — не отзываем"),
                    skip = true
                )
                else -> actions += Action(
                    Item(
                        key, title, Kind.RUNTIME, true, State.DENIED,
                        "откат к baseline"
                    ),
                    cmd = "pm revoke --user $user $pkg $key",
                    target = State.DENIED
                )
            }
        }

        // 2. appops: вернуть baseline-режим (или default, если записи не было).
        for (sp in SPECIALS) {
            val declared = planned.any { it.kind == Kind.APPOP && it.key == sp.op }
            val baseMode = baseline.appops[sp.op]
            if (!declared && baseMode == null) continue
            val nowMode = before.appOps[sp.op]
            when {
                nowMode == null || Perms.appOpState(nowMode) != State.GRANTED -> actions += Action(
                    Item(sp.op, sp.title, Kind.APPOP, true, State.SKIPPED, "сейчас не выдано"),
                    skip = true
                )
                baseMode != null && Perms.appOpState(baseMode) == State.GRANTED -> actions += Action(
                    Item(sp.op, sp.title, Kind.APPOP, true, State.GRANTED, "было разрешено до нас — не трогаем"),
                    skip = true
                )
                else -> {
                    val mode = baseMode ?: "default"
                    val detail = if (baseMode == null) {
                        "в baseline записи не было: вернули default"
                    } else {
                        "откат к $mode"
                    }
                    actions += Action(
                        Item(sp.op, sp.title, Kind.APPOP, true, State.DENIED, detail),
                        cmd = appOpsSetCmd(pkg, sp.op, mode, user),
                        target = Perms.appOpState(mode)
                    )
                }
            }
        }

        // 3. deviceidle.
        val baseIdle = baseline.idle
        when {
            before.idle != true -> actions += Action(
                Item(KEY_IDLE, "Не усыплять (deviceidle whitelist)", Kind.IDLE, false, State.SKIPPED, "не в whitelist"),
                skip = true
            )
            baseIdle == true -> actions += Action(
                Item(
                    KEY_IDLE, "Не усыплять (deviceidle whitelist)", Kind.IDLE, false,
                    State.GRANTED, "уже было в whitelist — не трогаем"
                ),
                skip = true
            )
            baseIdle == null -> actions += Action(
                Item(
                    KEY_IDLE, "Не усыплять (deviceidle whitelist)", Kind.IDLE, false,
                    State.GRANTED, "в baseline нет данных о whitelist — не трогаем"
                ),
                skip = true
            )
            else -> actions += Action(
                Item(
                    KEY_IDLE, "Не усыплять (deviceidle whitelist)", Kind.IDLE, false,
                    State.DENIED, "откат к baseline"
                ),
                cmd = "dumpsys deviceidle whitelist -$pkg",
                target = State.DENIED
            )
        }

        // Одна параллельная волна под таймаутом: зависший `pm revoke`/`appops set` не держит остальных.
        val errors = HashMap<String, String>()
        val okCmd = HashSet<String>()
        val run = actions.filter { !it.skip && it.cmd != null }
        val res = runBatch(adb, run.map { it.cmd!! })
        run.forEachIndexed { i, a ->
            val (o, out) = res[i]
            if (o == PermExec.Outcome.OK) okCmd += a.item.key else errors[a.item.key] = PermExec.reason(o, out)
        }

        val after = readState(ctx, adb, pkg, runtimeKeys, user, needAppOps = true, needIdle = true)
        val items = ArrayList<Item>(actions.size)
        for (a in actions) {
            if (a.skip) {
                items += a.item
                continue
            }
            val target = a.target ?: State.UNKNOWN
            expected[a.item.key] = target
            // Сброшенная в default операция пропадает из `appops get`: это DENIED, а не UNKNOWN,
            // иначе успешный откат appops всегда считался ошибкой.
            val st = if (a.item.kind == Kind.APPOP) {
                // appops.xml пишется с задержкой: без живого источника верим успешной команде.
                if (!after.appOpsLive && a.item.key in okCmd) target
                else Perms.appOpStateOrDefault(after.appOps, after.appOpsRead, a.item.key)
            } else {
                stateOf(after, a.item.key)
            }
            items += if (st == target) {
                a.item.copy(state = st)
            } else {
                a.item.copy(state = st, detail = errors[a.item.key] ?: "ожидали $target, получили $st")
            }
        }

        return buildReport(pkg, after.user, items, expected)
    }

    // ----------------------------------------------------------- внутреннее

    /** Сырой снимок: нужен и для публичного [snapshot], и для точного отката appops. */
    private data class RawState(
        val user: Int,
        val runtime: Map<String, Boolean>,
        /** op -> режим как его печатает `appops get`: allow/deny/ignore/default/foreground. */
        val appOps: Map<String, String>,
        /** null — `dumpsys deviceidle whitelist` не ответил или не запрашивался. */
        val idle: Boolean?,
        /** Runtime-состояние прочитано (dumpsys или PackageManager.checkPermission). */
        val runtimeRead: Boolean,
        /** appops прочитаны (AppOpsManager, appops.xml или `appops get`). */
        val appOpsRead: Boolean,
        /** appops из живого источника; только appops.xml (с задержкой записи) — false. */
        val appOpsLive: Boolean = false,
        /** Runtime-разрешения с SYSTEM_FIXED/POLICY_FIXED. */
        val fixed: Set<String> = emptySet()
    )

    private data class Baseline(
        val pkg: String,
        val user: Int,
        val runtime: Map<String, Boolean>,
        val appops: Map<String, String>,
        val idle: Boolean?,
        val createdAt: Long
    )

    private class Action(
        val item: Item,
        val cmd: String? = null,
        val target: State? = null,
        val skip: Boolean = false
    )

    /**
     * Снимок без висящих команд: `dumpsys package` (быстрый), AppOpsManager в процессе,
     * `cat /data/system/appops.xml`; `appops get` — только запасной путь и под таймаутом.
     */
    private fun readState(
        ctx: Context?,
        adb: Adb,
        pkg: String,
        runtimeKeys: Collection<String>,
        user: Int,
        needAppOps: Boolean,
        needIdle: Boolean
    ): RawState {
        val dump = sh(adb, "dumpsys package $pkg", PermExec.READ_TIMEOUT_S)
        val dumpOk = dump.first == 0 && dump.second.contains("Package [$pkg]")
        var runtime: Map<String, Boolean> =
            if (dumpOk) Perms.parseDumpsysPermissions(dump.second, user) else emptyMap()
        var runtimeRead = dumpOk
        if (!dumpOk && ctx != null) {
            // Запасной путь без shell: PackageManager знает состояние текущего пользователя.
            runCatching {
                val pm = ctx.packageManager
                runtime = runtimeKeys.associateWith { pm.checkPermission(it, pkg) == PackageManager.PERMISSION_GRANTED }
                runtimeRead = true
            }
        }
        val fixed = if (dumpOk) PermExec.parseFixed(dump.second, user) else emptySet()

        var appOps: Map<String, String> = emptyMap()
        var appOpsRead = false
        var appOpsLive = false
        if (needAppOps) {
            val uid = (if (dumpOk) PermExec.parseUid(dump.second, user) else null)
                ?: ctx?.let { c -> runCatching { c.packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull() }
            val ops = SPECIALS.map { it.op }
            val live = ctx?.let { liveAppOps(it, uid, pkg) }
            val xmlOut = sh(adb, "cat /data/system/appops.xml", PermExec.READ_TIMEOUT_S)
            val xml = if (xmlOut.first == 0) PermExec.appOpModesFromXml(xmlOut.second, pkg, uid, ops) else null
            when {
                live != null -> {
                    // allow из XML побеждает: защита от неверного uid в живой проверке.
                    appOps = live.mapValues { (k, v) -> if (xml?.get(k) == "allow") "allow" else v }
                    appOpsRead = true
                    appOpsLive = true
                }
                xml != null -> {
                    appOps = xml
                    appOpsRead = true
                }
                else -> {
                    val get = sh(adb, "appops get --user $user $pkg")
                    if (PermExec.classify(get.first, get.second) == PermExec.Outcome.OK) {
                        appOps = Perms.parseAppOps(get.second)
                        appOpsRead = true
                        appOpsLive = true
                    }
                }
            }
        }

        val idle = if (needIdle) {
            val idleDump = sh(adb, "dumpsys deviceidle whitelist", PermExec.READ_TIMEOUT_S)
            if (idleDump.first == 0) Perms.parseWhitelist(idleDump.second, pkg) else null
        } else null

        return RawState(
            user = user,
            runtime = runtime,
            appOps = appOps,
            idle = idle,
            runtimeRead = runtimeRead,
            appOpsRead = appOpsRead,
            appOpsLive = appOpsLive,
            fixed = fixed
        )
    }

    /**
     * Режимы спец-доступов через AppOpsManager (без shell, не виснет).
     * null — API < 29, нет uid или система не дала прочитать чужой uid.
     * ПРОВЕРИТЬ НА МАШИНЕ: разрешает ли F515 checkOperationRaw для чужого uid.
     */
    private fun liveAppOps(ctx: Context, uid: Int?, pkg: String): Map<String, String>? {
        if (Build.VERSION.SDK_INT < 29 || uid == null) return null
        val aom = ctx.getSystemService(AppOpsManager::class.java) ?: return null
        val res = LinkedHashMap<String, String>()
        for (sp in SPECIALS) {
            if (Build.VERSION.SDK_INT < sp.minSdk) continue
            val mode = runCatching { aom.unsafeCheckOpRawNoThrow(sp.opStr, uid, pkg) }.getOrNull() ?: return null
            res[sp.op] = PermExec.modeName(mode)
        }
        return res
    }

    private fun stateOf(s: RawState, key: String): State {
        if (s.runtime.containsKey(key)) {
            return if (s.runtime[key] == true) State.GRANTED else State.DENIED
        }
        if (s.appOps.containsKey(key)) return Perms.appOpState(s.appOps.getValue(key))
        if (key == KEY_IDLE) s.idle?.let { return if (it) State.GRANTED else State.DENIED }
        return State.UNKNOWN
    }

    private fun buildReport(
        pkg: String,
        user: Int,
        items: List<Item>,
        expected: Map<String, State>
    ): Report {
        var granted = 0
        var already = 0
        var skipped = 0
        var failures = 0
        var unconfirmed = 0
        for (it in items) {
            when (it.state) {
                // Перезапуск — не разрешение: в «выдано N» его не считаем.
                State.GRANTED -> when {
                    it.key == "restart" -> Unit
                    it.already -> already++
                    else -> granted++
                }
                State.SKIPPED -> skipped++
                else -> Unit
            }
            val want = expected[it.key]
            if (it.state != State.SKIPPED && want != null && it.state != want) {
                if (it.state == State.UNKNOWN) unconfirmed++ else failures++
            }
        }
        return Report(pkg, user, items, granted, skipped, failures, already, unconfirmed)
    }

    private fun appOpsSetCmd(pkg: String, op: String, mode: String, user: Int): String =
        if (op == "MANAGE_EXTERNAL_STORAGE") "appops set --uid --user $user $pkg $op $mode"
        else "appops set --user $user $pkg $op $mode"

    /**
     * Перезапуск без `monkey`: остановить и запустить launcher-activity.
     * Возвращает текст ошибки или null. ПРОВЕРИТЬ НА МАШИНЕ (resolve-activity).
     */
    private fun restartApp(adb: Adb, pkg: String): String? {
        val stop = sh(adb, "am force-stop $pkg")
        if (PermExec.classify(stop.first, stop.second) == PermExec.Outcome.ERROR) {
            return "force-stop: ${firstLine(stop.second)}"
        }
        val resolve = sh(
            adb,
            "cmd package resolve-activity --brief " +
                "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER $pkg"
        )
        val component = Perms.parseResolveActivity(resolve.second)
            ?: return "не нашёл launcher-activity"
        val start = sh(adb, "am start -n $component")
        return when (PermExec.classify(start.first, start.second)) {
            PermExec.Outcome.ERROR -> "am start: ${firstLine(start.second)}"
            else -> null
        }
    }

    private fun firstLine(out: String): String {
        val lines = out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(2).toList()
        return if (lines.isEmpty()) "exit != 0" else lines.joinToString(" ").take(200)
    }

    /** Одна команда под `timeout -s KILL`; исключение ADB -> (-1, текст). */
    private fun sh(adb: Adb, cmd: String, sec: Int = PermExec.CMD_TIMEOUT_S): Pair<Int, String> = try {
        val r = adb.shell(PermExec.wrap(cmd, sec))
        r.exitCode to r.output
    } catch (t: Throwable) {
        -1 to (t.message ?: t.javaClass.simpleName)
    }

    /** Параллельная волна команд (каждая ≤ [PermExec.CMD_TIMEOUT_S]); результат по индексу. */
    private fun runBatch(adb: Adb, cmds: List<String>): List<Pair<PermExec.Outcome, String>> {
        if (cmds.isEmpty()) return emptyList()
        val out = try {
            adb.shell(PermExec.batchScript(cmds)).output
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            return cmds.map { PermExec.Outcome.ERROR to msg }
        }
        val parsed = PermExec.parseBatch(out)
        return cmds.indices.map { i ->
            val r = parsed[i] ?: return@map PermExec.Outcome.ERROR to "нет ответа от shell"
            PermExec.classify(r.first, r.second) to r.second
        }
    }

    // ------------------------------------------------------------- baseline

    private fun baselineFile(ctx: Context, pkg: String): File =
        File(File(ctx.filesDir, "perm"), "$pkg.json")

    private fun readBaseline(ctx: Context, pkg: String): Baseline? {
        val f = baselineFile(ctx, pkg)
        if (!f.isFile) return null
        return runCatching {
            val o = JSONObject(f.readText(Charsets.UTF_8))
            if (o.optString("pkg") != pkg) return@runCatching null

            val runtime = LinkedHashMap<String, Boolean>()
            o.optJSONObject("runtime")?.let { r ->
                for (k in r.keys()) runtime[k] = r.optBoolean(k, false)
            }
            val appops = LinkedHashMap<String, String>()
            o.optJSONObject("appops")?.let { a ->
                for (k in a.keys()) appops[k] = a.optString(k, "default")
            }
            val idle = if (o.has("idle") && !o.isNull("idle")) o.optBoolean("idle", false) else null

            Baseline(
                pkg = pkg,
                user = o.optInt("user", 0),
                runtime = runtime,
                appops = appops,
                idle = idle,
                createdAt = o.optLong("createdAt", 0L)
            )
        }.getOrNull()
    }

    private fun saveBaseline(ctx: Context, b: Baseline) {
        val f = baselineFile(ctx, b.pkg)
        if (f.exists()) return
        val dir = f.parentFile ?: return
        dir.mkdirs()

        val o = JSONObject()
        o.put("pkg", b.pkg)
        o.put("user", b.user)
        o.put("createdAt", b.createdAt)
        val runtime = JSONObject()
        for ((k, v) in b.runtime) runtime.put(k, v)
        o.put("runtime", runtime)
        val appops = JSONObject()
        for ((k, v) in b.appops) appops.put(k, v)
        o.put("appops", appops)
        if (b.idle != null) o.put("idle", b.idle)

        // tmp + rename: не оставлять половину файла при сбое записи.
        val tmp = File(dir, f.name + ".tmp")
        tmp.writeText(o.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
    }

    // --------------------------------------------------------------- подписи

    private val TITLES = mapOf(
        "android.permission.CAMERA" to "Камера",
        "android.permission.RECORD_AUDIO" to "Микрофон",
        "android.permission.ACCESS_FINE_LOCATION" to "Точная геолокация",
        "android.permission.ACCESS_COARSE_LOCATION" to "Примерная геолокация",
        "android.permission.ACCESS_BACKGROUND_LOCATION" to "Геолокация в фоне",
        "android.permission.READ_EXTERNAL_STORAGE" to "Чтение файлов",
        "android.permission.WRITE_EXTERNAL_STORAGE" to "Запись файлов",
        "android.permission.READ_MEDIA_IMAGES" to "Чтение фото",
        "android.permission.READ_MEDIA_VIDEO" to "Чтение видео",
        "android.permission.READ_MEDIA_AUDIO" to "Чтение аудио",
        "android.permission.READ_PHONE_STATE" to "Состояние телефона и сети",
        "android.permission.CALL_PHONE" to "Звонки",
        "android.permission.ANSWER_PHONE_CALLS" to "Ответ на звонки",
        "android.permission.READ_CALL_LOG" to "Журнал звонков (чтение)",
        "android.permission.WRITE_CALL_LOG" to "Журнал звонков (запись)",
        "android.permission.PROCESS_OUTGOING_CALLS" to "Обработка исходящих",
        "android.permission.READ_CONTACTS" to "Контакты (чтение)",
        "android.permission.WRITE_CONTACTS" to "Контакты (запись)",
        "android.permission.GET_ACCOUNTS" to "Аккаунты",
        "android.permission.READ_CALENDAR" to "Календарь (чтение)",
        "android.permission.WRITE_CALENDAR" to "Календарь (запись)",
        "android.permission.READ_SMS" to "SMS (чтение)",
        "android.permission.SEND_SMS" to "SMS (отправка)",
        "android.permission.RECEIVE_SMS" to "SMS (приём)",
        "android.permission.POST_NOTIFICATIONS" to "Уведомления",
        "android.permission.BODY_SENSORS" to "Датчики тела",
        "android.permission.ACTIVITY_RECOGNITION" to "Распознавание активности",
        "android.permission.BLUETOOTH_SCAN" to "Bluetooth (поиск)",
        "android.permission.BLUETOOTH_ADVERTISE" to "Bluetooth (реклама)",
        "android.permission.BLUETOOTH_CONNECT" to "Bluetooth (подключение)",
        "android.permission.NEARBY_WIFI_DEVICES" to "Устройства Wi-Fi рядом"
    )

    private fun titleOf(perm: String): String =
        TITLES[perm] ?: perm.removePrefix("android.permission.").lowercase().replace('_', ' ')
}

/**
 * Чистая логика: парсеры вывода ADB и фильтрация плана.
 * Вынесено отдельно, чтобы тестировать в JVM без Android SDK (только строки).
 */
internal object Perms {

    /** PermissionInfo.PROTECTION_MASK_BASE; значение зафиксировано платформой. */
    const val PROTECTION_MASK = 0xf

    /** PermissionInfo.PROTECTION_DANGEROUS. */
    const val PROTECTION_DANGEROUS = 1

    const val FINE_LOCATION = "android.permission.ACCESS_FINE_LOCATION"
    const val COARSE_LOCATION = "android.permission.ACCESS_COARSE_LOCATION"
    const val BACKGROUND_LOCATION = "android.permission.ACCESS_BACKGROUND_LOCATION"

    /** Разрешения, появившиеся после minSdk 26: на старом SDK их не планируем. */
    val MIN_SDK: Map<String, Int> = mapOf(
        BACKGROUND_LOCATION to 29,
        "android.permission.ACTIVITY_RECOGNITION" to 29,
        "android.permission.ACCESS_MEDIA_LOCATION" to 29,
        "android.permission.BLUETOOTH_SCAN" to 31,
        "android.permission.BLUETOOTH_ADVERTISE" to 31,
        "android.permission.BLUETOOTH_CONNECT" to 31,
        "android.permission.UWB_RANGING" to 31,
        "android.permission.BODY_SENSORS_BACKGROUND" to 31,
        "android.permission.POST_NOTIFICATIONS" to 33,
        "android.permission.READ_MEDIA_IMAGES" to 33,
        "android.permission.READ_MEDIA_VIDEO" to 33,
        "android.permission.READ_MEDIA_AUDIO" to 33,
        "android.permission.NEARBY_WIFI_DEVICES" to 33,
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED" to 34
    )

    data class Decision(val permission: String, val state: PermissionManager.State, val detail: String = "")

    /**
     * Отобрать runtime-разрешения из объявленных.
     *
     * @param requested имена из `requestedPermissions`
     * @param protection имя -> base protectionLevel; отсутствие ключа или null — система не знает
     * @param sdk Build.VERSION.SDK_INT
     */
    fun filterPlan(
        requested: Collection<String>,
        protection: Map<String, Int?>,
        sdk: Int,
        specials: Set<String> = emptySet()
    ): List<Decision> {
        val out = ArrayList<Decision>()
        for (p in requested.distinct().sorted()) {
            if (p in specials) continue
            val min = MIN_SDK[p]
            if (min != null && sdk < min) {
                out += Decision(p, PermissionManager.State.SKIPPED, "появилось в API $min")
                continue
            }
            if (!protection.containsKey(p) || protection[p] == null) {
                out += Decision(p, PermissionManager.State.SKIPPED, "нет в системе (SDK $sdk)")
                continue
            }
            if (protection.getValue(p) != PROTECTION_DANGEROUS) continue
            out += Decision(p, PermissionManager.State.UNKNOWN)
        }
        return out
    }

    /** Порядок выдачи: FINE, COARSE, затем фон, затем остальные по алфавиту. */
    fun orderRuntime(perms: List<String>): List<String> {
        val set = perms.toSet()
        val head = listOf(FINE_LOCATION, COARSE_LOCATION).filter { it in set }
        val mid = if (BACKGROUND_LOCATION in set) listOf(BACKGROUND_LOCATION) else emptyList()
        val tail = perms.filter { it != FINE_LOCATION && it != COARSE_LOCATION && it != BACKGROUND_LOCATION }
            .distinct()
            .sorted()
        return head + mid + tail
    }

    /** `am get-current-user` печатает число; не смогли — 0. */
    fun parseCurrentUser(out: String): Int {
        val t = out.trim()
        val v = t.toIntOrNull()
            ?: Regex("""(-?\d+)""").find(t)?.groupValues?.get(1)?.toIntOrNull()
            ?: return 0
        return if (v in 0..999) v else 0
    }

    private val USER_HEADER = Regex("""^User\s+(\d+):""")
    private val RUNTIME_LINE = Regex("""^([\w.]+):\s*granted=(true|false)""")

    /**
     * Разобрать `dumpsys package <pkg>`: runtime-разрешения только для [user].
     *
     * Android 11 печатает блок `User N:` -> `runtime permissions:` -> строки
     * `android.permission.X: granted=true, flags=[...]`. Блок `install permissions:`
     * игнорируется (там granted= означает совсем другое).
     */
    fun parseDumpsysPermissions(out: String, user: Int): Map<String, Boolean> {
        val res = LinkedHashMap<String, Boolean>()
        var currentUser = -1
        var inRuntime = false
        for (raw in out.lineSequence()) {
            val t = raw.trim()
            val u = USER_HEADER.find(t)
            if (u != null) {
                currentUser = u.groupValues[1].toIntOrNull() ?: -1
                inRuntime = false
                continue
            }
            if (t == "runtime permissions:") {
                // Без маркера пользователя (старый дамп) считаем, что это и есть нужный.
                inRuntime = currentUser == -1 || currentUser == user
                continue
            }
            if (!inRuntime) continue
            val m = RUNTIME_LINE.find(t)
            if (m != null) {
                res[m.groupValues[1]] = m.groupValues[2] == "true"
                continue
            }
            if (t.endsWith(":")) inRuntime = false
        }
        return res
    }

    private val OP_LINE =
        Regex("""([A-Z][A-Z0-9_]{2,}):\s*(allow|deny|ignore|default|foreground|ask|errored)\b""")

    /**
     * Разобрать `appops get <pkg>`: op -> режим.
     * Строки `Uid mode: OP: mode` и обычные `OP: mode` смешиваются. Если uid-режим
     * задан, действует он (Android), поэтому uid имеет приоритет над package-режимом.
     */
    fun parseAppOps(out: String): Map<String, String> {
        val uid = LinkedHashMap<String, String>()
        val pkg = LinkedHashMap<String, String>()
        for (raw in out.lineSequence()) {
            val t = raw.trim()
            val m = OP_LINE.find(t) ?: continue
            val op = m.groupValues[1]
            val mode = m.groupValues[2]
            if (t.startsWith("Uid mode:")) uid[op] = mode else pkg[op] = mode
        }
        val res = LinkedHashMap<String, String>(pkg)
        res.putAll(uid)
        return res
    }

    /** Есть ли [pkg] в `dumpsys deviceidle whitelist` (строки `kind,pkg,uid`). */
    fun parseWhitelist(out: String, pkg: String): Boolean =
        out.lineSequence().any { line ->
            val parts = line.trim().split(',')
            parts.size >= 2 && parts[1].trim() == pkg
        }

    /**
     * Состояние appop по снимку `appops get`. Операция в режиме default без истории
     * (в т.ч. только что сброшенная откатом) не печатается вовсе: при успешном чтении
     * её отсутствие — это default, а не «неизвестно». Не прочитали — UNKNOWN.
     */
    fun appOpStateOrDefault(appOps: Map<String, String>, read: Boolean, op: String): PermissionManager.State =
        if (!read) PermissionManager.State.UNKNOWN else appOpState(appOps[op] ?: "default")

    /** Режим appop -> State. */
    fun appOpState(mode: String): PermissionManager.State = when (mode) {
        "allow" -> PermissionManager.State.GRANTED
        "deny", "ignore", "default", "foreground", "ask", "errored" -> PermissionManager.State.DENIED
        else -> PermissionManager.State.UNKNOWN
    }

    private val COMPONENT = Regex("""^([A-Za-z][\w.]*)/([.\w$]+)$""")

    /** Последняя строка вида `pkg/.Activity` из `cmd package resolve-activity --brief`. */
    fun parseResolveActivity(out: String): String? {
        var found: String? = null
        for (line in out.lineSequence()) {
            val t = line.trim()
            if (COMPONENT.matches(t)) found = t
        }
        return found
    }
}
