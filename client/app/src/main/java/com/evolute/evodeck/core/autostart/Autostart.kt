package com.evolute.evodeck.core.autostart

import android.content.Context
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.BootLog
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Автозапуск приложений после загрузки ГУ.
 *
 * Список пакетов хранится в `SharedPreferences("autostart")` как JSON-массив строк.
 * Компонент берётся из `getLaunchIntentForPackage(pkg)`, запуск — `am start` от shell.
 * Без wakelock и AlarmManager: Android сам решает, когда показать окно, а EvoDeck
 * не держит устройство бодрым.
 *
 * Ограничения: работает после перезагрузки ([runOnBoot] из BootReceiver). Запуск после
 * сна/ACC off пока не реализован — см. `docs/AUTOSTART.md`.
 */
object Autostart {

    private const val PREFS = "autostart"
    private const val KEY = "pkgs"

    /** Защита от «автозапуска всего»: больше десяти приложений на boot не нужно. */
    const val MAX = 10

    /** Сохранённый список пакетов (уже нормализованный). */
    fun list(ctx: Context): List<String> =
        decode(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

    /**
     * Сохраняет список: обрезка пробелов, дедуп, лимит [MAX]. Пишет сразу на диск (`commit`): ГУ могут
     * выключить через секунду после «Сохранить». false — не записалось.
     */
    fun set(ctx: Context, pkgs: List<String>): Boolean {
        val want = normalize(pkgs)
        val ok = runCatching {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, encode(want)).commit()
        }.getOrDefault(false) && list(ctx) == want
        Journal.line("autostart: ${if (ok) "сохранено" else "НЕ СОХРАНЕНО"} ${describe(want)}")
        return ok
    }

    /** «2: ru.a, ru.b» — для журнала. */
    fun describe(pkgs: List<String>): String =
        if (pkgs.isEmpty()) "0 (список пуст)" else "${pkgs.size}: ${pkgs.joinToString()}"

    fun add(ctx: Context, pkg: String) = set(ctx, list(ctx) + pkg)

    fun remove(ctx: Context, pkg: String) = set(ctx, list(ctx).filter { it != pkg })

    /** Итог по одному пакету. */
    data class Result(val pkg: String, val ok: Boolean, val detail: String)

    /** Что запускать: без самого EvoDeck, не больше [MAX]. */
    fun plan(saved: List<String>, own: String): List<String> = saved.filter { it != own }.take(MAX)

    /** Как из лаунчера: уже открытое приложение поднимается, а не создаётся второй раз. */
    fun startArgs(component: String): String =
        "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -f 0x10200000 -n ${sh(component)}"

    /** «Запущено 2 из 3; не вышло: ru.c». */
    fun summary(r: List<Result>): String {
        val bad = r.filter { !it.ok }
        return "Запущено ${r.size - bad.size} из ${r.size}" +
            if (bad.isEmpty()) "" else "; не вышло: ${bad.joinToString { it.pkg }}"
    }

    /**
     * Запускает [pkgs] по порядку: последнее остаётся сверху. Ошибка по одному пакету не прерывает остальные.
     * По каждому — строка в журнал с кодом и выводом `am start`, затем одна проверка, живы ли процессы.
     */
    fun apply(
        adb: Adb, ctx: Context, deadline: Deadline = Deadline.NONE, pkgs: List<String> = plan(list(ctx), ctx.packageName)
    ): List<Result> {
        if (pkgs.isEmpty()) {
            Journal.line("autostart: список пуст — запускать нечего")
            return emptyList()
        }
        val out = pkgs.mapIndexed { i, pkg ->
            // Пауза между запусками: иначе порядок окон случайный.
            if (i > 0) deadline.pause(GAP_MS)
            val r = if (deadline.expired) Result(pkg, false, "не запускался: срок вышел") else start(adb, ctx, pkg)
            Journal.line("autostart: $pkg — ${if (r.ok) "ok" else "ошибка"}: ${r.detail}")
            r
        }
        if (out.any { it.ok } && deadline.pause(CHECK_MS)) runCatching {
            val alive = out.filter { it.ok }.joinToString {
                val pid = adb.shell("pidof ${sh(it.pkg)}").output.trim()
                "${it.pkg} ${if (pid.isEmpty()) "процесса нет" else "pid=$pid"}"
            }
            Journal.line("autostart: проверка — $alive")
        }
        return out
    }

    private fun start(adb: Adb, ctx: Context, pkg: String): Result = try {
        // Берём компонент из launch intent: `resolve-activity --brief` без
        // MAIN/LAUNCHER может вернуть чужую activity или ResolverActivity.
        val component = ctx.packageManager.getLaunchIntentForPackage(pkg)?.component
            ?.let { "${it.packageName}/${it.className}" } ?: throw IOException("нет экрана запуска или приложение удалено")
        val r = adb.binderShell("am start ${startArgs(component)}")
        Result(pkg, SelfLaunch.amStartOk(r.exitCode, r.output), "am start код ${r.exitCode}, $component: " +
            r.output.trim().replace(Regex("\\s+"), " ").take(200))
    } catch (t: Throwable) {
        Result(pkg, false, t.message ?: t.javaClass.simpleName)
    }

    /**
     * Загрузка ГУ: своим потоком, а не в конце очереди BootReceiver, где на медленном старте истекал общий срок и
     * до автозапуска дело не доходило. Ждёт [START_DELAY_MS] (EvoDeck уже открыт, штатный лаунчер поднялся), затем
     * ADB — до [ADB_WAIT_MS]. Любой исход, включая «не дождались», попадает в журнал и boots.log.
     */
    fun runOnBoot(ctx: Context) {
        val app = ctx.applicationContext
        if (!bootStarted.compareAndSet(false, true)) return
        Thread({
            runCatching { boot(app) }.onFailure { report(app, "autostart: сбой — ${it.message ?: it.javaClass.simpleName}") }
        }, "evodeck-autostart").apply { isDaemon = true }.start()
    }

    private fun boot(app: Context) {
        val pkgs = plan(list(app), app.packageName)
        if (pkgs.isEmpty()) {
            report(app, "autostart: список пуст — запускать нечего")
            return
        }
        report(app, "autostart: в списке ${describe(pkgs)}; запуск через ${START_DELAY_MS / 1000} с")
        Deadline.NONE.pause(START_DELAY_MS)
        val wait = Deadline.after(ADB_WAIT_MS)
        // До первого запуска: проверка SelfLaunch не должна поднять EvoDeck между приложениями.
        SelfLaunch.foreignStarted = true
        var left = pkgs
        var started = 0
        var retried = false
        var why = "ADB не ответил за ${ADB_WAIT_MS / 1000} с"
        var last: List<Result> = emptyList()
        while (!wait.expired) {
            val adb = Adb(app, socketTimeout = 12_000, connectTimeout = 2_000)
            try {
                adb.connect()
                val silent = adb.ping()
                if (silent == null) {
                    last = apply(adb, app, Deadline.after(60_000L), left)
                    started += last.count { it.ok }
                    // Второй проход — только для несостоявшихся: adbd на загрузке перезапускается от root и рвёт сессию.
                    val failed = last.filter { !it.ok }.map { it.pkg }
                    if (failed.isEmpty() || retried) break
                    retried = true
                    left = failed
                }
                why = "ADB не ответил: $silent"
            } catch (t: Throwable) {
                why = "ADB: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                runCatching { adb.close() }
            }
            wait.pause(RETRY_MS)
        }
        report(app, if (last.isEmpty()) "autostart: не запущено ${pkgs.size} — $why"
        else "autostart: запущено $started из ${pkgs.size}" +
            last.filter { !it.ok }.let { b -> if (b.isEmpty()) "" else "; не вышло: ${b.joinToString { it.pkg }}" })
        if (started == 0) {
            SelfLaunch.foreignStarted = false
            if (SelfLaunch.openHomeAfterAutostart(SelfLaunch.isEnabled(app), 0, SelfLaunch.homeSeen)) {
                SelfLaunch.launch(app, null, "autostart-empty")
            }
        }
    }

    private fun report(app: Context, line: String) {
        Journal.line(line)
        BootLog.record(app, line)
    }

    private val bootStarted = AtomicBoolean(false)
    const val START_DELAY_MS = 12_000L
    private const val ADB_WAIT_MS = 120_000L
    private const val RETRY_MS = 3_000L
    private const val GAP_MS = 1_000L
    private const val CHECK_MS = 2_000L

    // ------------------------------------------------------- чистые помощники

    /** JSON-массив строк -> список. Понимает и старый формат через запятую. */
    fun decode(raw: String?): List<String> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        if (!text.startsWith("[")) {
            return normalize(text.split(',', '\n').map { it.trim() })
        }
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            if (text[i] != '"') {
                i++
                continue
            }
            val sb = StringBuilder()
            i++
            while (i < text.length && text[i] != '"') {
                if (text[i] == '\\' && i + 1 < text.length) {
                    i++
                    sb.append(text[i])
                } else {
                    sb.append(text[i])
                }
                i++
            }
            out += sb.toString()
            i++
        }
        return normalize(out)
    }

    /** Список -> JSON-массив строк (без внешних зависимостей, детерминированно). */
    fun encode(pkgs: List<String>): String =
        normalize(pkgs).joinToString(prefix = "[", postfix = "]", separator = ",") { pkg ->
            "\"" + pkg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }

    /** Обрезка, удаление пустых, дедуп с сохранением порядка, лимит [MAX]. */
    fun normalize(pkgs: List<String>): List<String> =
        pkgs.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX)
            .toList()

    private fun sh(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
