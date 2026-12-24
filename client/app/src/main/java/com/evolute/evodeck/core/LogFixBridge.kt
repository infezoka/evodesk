package com.evolute.evodeck.core

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.evolute.evodeck.core.keep.KeeperPlan
import java.io.File
import java.util.concurrent.locks.ReentrantLock

/**
 * «Фиксы прошивки: логи» (docs/FIRMWARE-LOG-FIXES.md): кольцо logd 2 МБ, Навигатор/Huawei Maps
 * в prune-списке logd, остановка заводской отладки (systemlogserver → /androidlog, tcpdump →
 * /data/tcpdump1), обрезка логов. Скрипт `evo-logfix-apply.sh` (root shell, без инжекта).
 *
 * Тумблер `features/f_firmware_logs`, по умолчанию ВКЛ:
 * после обновления применяется сам на загрузке ([com.evolute.evodeck.api.BootReceiver]), затем
 * [com.evolute.evodeck.core.keep.FeatureKeeper] read-only проверкой (`check`) возвращает то, что
 * прошивка подняла снова после ребута. Выключение тумблера — `off` (откат к сохранённому).
 */
object LogFixBridge {

    const val FEATURE_ID = "firmware_logs"
    const val SCRIPT = "evo-logfix-apply.sh"
    const val PREF_FILE = "features"
    const val PREF_KEY = "f_$FEATURE_ID"
    const val DEFAULT_ON = true

    private const val LOG_MAX = 32 * 1024L

    @Volatile private var lastCheckAt = 0L
    @Volatile private var lastApplyAt = 0L
    @Volatile private var lastNote = ""
    @Volatile private var cleaned = false
    @Volatile private var lastOkAt = 0L

    /** На загрузке BootReceiver и хранитель приходят сюда почти разом: второй скрипт рядом с первым не нужен. */
    private val gate = ReentrantLock()

    private const val STATE_FILE = "evodeck_logfix"
    private const val KEY_CLEAN_BOOT = "clean_boot"

    fun isEnabled(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        return LogFixPlan.enabledFrom(if (p.contains(PREF_KEY)) p.getBoolean(PREF_KEY, DEFAULT_ON) else null)
    }

    /** Синхронно применить (`on`), если тумблер включён. Итог — в `files/logfix-bridge.log`. */
    fun ensure(ctx: Context, reason: String, adbShell: AdbShell? = null, deadline: Deadline = Deadline.NONE): String? {
        val app = ctx.applicationContext
        if (!isEnabled(app) || !isMainProcess(app)) return null
        if (!gate.tryLock()) return null
        try {
            // Хранитель успел раньше загрузки: повтор через несколько секунд ничего не изменит.
            if (reason == "boot" && LogFixPlan.fresh(lastOkAt, SystemClock.elapsedRealtime())) return null
            lastApplyAt = SystemClock.elapsedRealtime()
            val line = runCatching {
                KeeperPlan.applyUnlessOff(
                    { isEnabled(app) },
                    { if (adbShell != null) adbShell.apply(deadline, SCRIPT, "on") else Applier.applyScript(app, SCRIPT, "on") },
                    { Applier.applyScript(app, SCRIPT, "off") }
                ) ?: return null
            }.fold({ LogFixPlan.resultLine(it) }, { "error: ${it.message ?: "?"}" })
            if (line.startsWith("APPLY_OK")) lastOkAt = SystemClock.elapsedRealtime()
            log(app, "$reason: ${line.take(300)}")
            return line
        } finally {
            gate.unlock()
        }
    }

    /** Чистили ли уже в этой загрузке; иначе — запомнить, что чистим. Процесс за одну загрузку стартует много раз. */
    private fun claimClean(app: Context): Boolean {
        cleaned = true
        val boot = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, 0) }.getOrDefault(0)
        val p = app.getSharedPreferences(STATE_FILE, Context.MODE_PRIVATE)
        if (LogFixPlan.cleanedThisBoot(p.getInt(KEY_CLEAN_BOOT, 0), boot)) return false
        p.edit().putInt(KEY_CLEAN_BOOT, boot).apply()
        return true
    }

    /**
     * Хранитель: не чаще [LogFixPlan.CHECK_GAP_MS] (и сразу после пробуждения) read-only `check`;
     * сбилось — `on`, но не чаще [LogFixPlan.REAPPLY_GAP_MS]. [shell] — проба хранителя (     * сессия ADB). Возвращает строку для журнала только при смене итога (антиспам), иначе null.
     */
    fun keep(ctx: Context, wakeAtMs: Long, shell: (String) -> String): String? {
        val app = ctx.applicationContext
        if (!isEnabled(app)) return null
        val now = SystemClock.elapsedRealtime()
        // Гигабайтные заводские дампы: раз за загрузку и подальше от старта.
        if (LogFixPlan.cleanDue(cleaned, now) && claimClean(app)) {
            val out = runCatching { Applier.applyScript(app, SCRIPT, "clean") }.getOrElse { it.message ?: "ошибка" }
            val line = LogFixPlan.resultLine(out).take(200)
            log(app, "clean: $line")
            return "фиксы логов: $line"
        }
        if (!LogFixPlan.checkDue(lastCheckAt, wakeAtMs, now)) return null
        lastCheckAt = now
        val state = LogFixPlan.parseCheck(
            runCatching { shell("sh '/data/local/tmp/evodeck/apply/$SCRIPT' check") }.getOrDefault("")
        ) ?: return null
        val drift = LogFixPlan.drift(state)
        if (drift.isEmpty()) return noteOnce("ok", null)
        if (!LogFixPlan.reapplyAllowed(lastApplyAt, now)) return noteOnce("wait:" + drift.joinToString(","), null)
        val out = ensure(app, "keeper(${drift.joinToString(",")})") ?: return null
        return noteOnce((if (out.contains("APPLY_OK")) "fixed" else "fail") + ":" + drift.joinToString(","),
            "фиксы логов: сбилось (${drift.joinToString(", ")}) — ${out.take(160)}")
    }

    private fun noteOnce(key: String, msg: String?): String? {
        if (key == lastNote) return null
        lastNote = key
        return msg
    }

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "logfix-bridge.log")
            if (f.length() > LOG_MAX) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}

/** Чистая логика [LogFixBridge] и зеркало правил `evo-logfix-apply.sh` (JVM-тесты без Android). */
object LogFixPlan {

    const val RING_SIZE = "2M"
    const val BASE_PRUNE = "~! ~1000/!"
    val PACKAGES = listOf("ru.yandex.yandexnavi", "com.huawei.maps.auto.app")

    /** Проверка хранителем — не чаще (после пробуждения — сразу на первом тике). */
    const val CHECK_GAP_MS = 5 * 60_000L
    /** Переприменение по сбитому состоянию — не чаще. */
    const val REAPPLY_GAP_MS = 10 * 60_000L

    /** Чистка старых заводских дампов — не раньше этого времени после включения ГУ (elapsedRealtime). */
    const val CLEAN_AFTER_MS = 10 * 60_000L

    fun cleanDue(done: Boolean, uptimeMs: Long): Boolean = !done && uptimeMs >= CLEAN_AFTER_MS

    /** [boot] — `Settings.Global.BOOT_COUNT`; 0 — система его не отдала, тогда по-прежнему раз за процесс. */
    fun cleanedThisBoot(savedBoot: Int, boot: Int): Boolean = boot > 0 && savedBoot == boot

    /** Только что применено удачно. */
    fun fresh(lastOkAt: Long, now: Long): Boolean = lastOkAt > 0L && now - lastOkAt < REAPPLY_GAP_MS

    fun enabledFrom(stored: Boolean?): Boolean = stored ?: LogFixBridge.DEFAULT_ON

    /**
     * Новый prune-список (как `lf_merge` в скрипте): из [current] убрать прошлые записи
     * [prevOurs] (uid мог смениться после переустановки) и дубли, чужие сохранить; пусто —
     * [BASE_PRUNE]; дописать недостающие [ours].
     */
    fun mergePrune(current: String, prevOurs: List<String>, ours: List<String>): String {
        val out = ArrayList<String>()
        for (t in tokens(current)) if (t !in prevOurs && t !in out) out.add(t)
        if (out.isEmpty()) out.addAll(tokens(BASE_PRUNE))
        for (t in ours) if (t !in out) out.add(t)
        return out.joinToString(" ")
    }

    /** Записи prune по uid пакетов; пакет не установлен (uid null/не число) — пропуск. */
    fun ourTokens(uids: Map<String, String?>): List<String> =
        PACKAGES.mapNotNull { p -> uids[p]?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.let { "~$it" } }

    /** Откат prune-списка: убрать только записи. */
    fun rollbackPrune(current: String, ours: List<String>): String = mergePrune(current, ours, emptyList())

    fun tokens(s: String): List<String> = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

    // ---- check ---------------------------------------------------------------------------

    /** Строка `LOGFIX_STATE` скрипта (`check`). */
    data class State(
        val status: String,
        val size: String,
        val main: String,
        /** ~uid, которых нет в текущем prune-списке. */
        val missing: List<String>,
        val sls: String,
        val tcpdump: Int
    )

    fun parseCheck(out: String): State? {
        val line = out.lines().map { it.trim() }.lastOrNull { it.startsWith("LOGFIX_STATE ") } ?: return null
        val kv = HashMap<String, String>()
        for (t in tokens(line.removePrefix("LOGFIX_STATE "))) {
            val i = t.indexOf('=')
            if (i > 0) kv[t.substring(0, i)] = t.substring(i + 1)
        }
        val miss = kv["miss"].orEmpty().let { if (it.isEmpty() || it == "-") emptyList() else it.split(',').filter { s -> s.isNotEmpty() } }
        return State(
            status = kv["status"].orEmpty(),
            size = kv["size"].orEmpty(),
            main = kv["main"].orEmpty(),
            missing = miss,
            sls = kv["sls"].orEmpty().let { if (it == "-") "" else it },
            tcpdump = kv["tcpdump"]?.toIntOrNull() ?: 0
        )
    }

    /** Что сбилось (пусто — всё на месте). Статус off — пользователь выключил скриптом: не трогаем. */
    fun drift(s: State): List<String> {
        if (s.status == "off") return emptyList()
        val d = ArrayList<String>()
        if (s.size != RING_SIZE) d.add("size=${s.size.ifEmpty { "-" }}")
        if (s.main.isNotEmpty() && s.main != RING_SIZE) d.add("main=${s.main}")
        if (s.missing.isNotEmpty()) d.add("prune")
        if (s.sls == "running") d.add("systemlogserver")
        if (s.tcpdump > 0) d.add("tcpdump")
        return d
    }

    fun checkDue(lastCheckAt: Long, wakeAt: Long, now: Long): Boolean =
        lastCheckAt <= 0L || lastCheckAt < wakeAt || now - lastCheckAt >= CHECK_GAP_MS

    fun reapplyAllowed(lastApplyAt: Long, now: Long): Boolean =
        lastApplyAt <= 0L || now - lastApplyAt >= REAPPLY_GAP_MS

    /** Итоговая строка скрипта (APPLY_*), иначе последняя непустая. */
    fun resultLine(out: String): String {
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return lines.lastOrNull { it.startsWith("APPLY_") } ?: lines.lastOrNull() ?: ""
    }
}
