package com.evolute.evodeck.core.navi

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.perm.A11yRebind
import com.evolute.evodeck.core.perm.A11yRebind.Action
import com.evolute.evodeck.core.perm.A11yRebind.Local
import com.evolute.evodeck.core.perm.SelfGrant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Возвращает [NaviAccessibilityService], если после обновления APK, перезагрузки или падения процесса она включена, но не работает
 * (docs/SELF-GRANT.md «Служба доступности после обновления»). Проверяют хранитель раз в минуту и кнопка 231, когда служба не ответила.
 *
 * Пока служба здорова, проверка — один вызов внутри процесса, без ADB. Службу, которую выключил пользователь, не включает.
 */
object NaviA11yGuard {
    private const val PREFS = "navi_a11y"
    private const val K_PENDING = "pending"
    private const val K_KEY = "key"
    private const val K_COUNT = "count"
    private const val K_AT = "at"

    /** Пустой список окон бывает и на мгновение, при смене экрана. */
    private const val BLIND_RECHECK_MS = 2_000L
    private const val CONNECT_WAIT_MS = 8_000L
    private const val ADB_MS = 20_000L

    const val MANUAL = "«Настройки» → «Специальные возможности» → EvoDeck: выключите и включите"

    private val busy = AtomicBoolean(false)
    private var waits = 0
    private var lastNote = ""

    /** Ничего не бросает; не с главного потока. [adb] зовётся, только если служба не работает. true — служба работает. */
    fun check(ctx: Context, reason: String, adb: () -> Adb?): Boolean {
        val app = ctx.applicationContext
        if (!busy.compareAndSet(false, true)) return false
        return try {
            runCatching { doCheck(app, reason, adb) }.getOrElse {
                note("служба доступности [$reason]: проверка не удалась — ${it.message ?: it.javaClass.simpleName}")
                false
            }
        } finally {
            busy.set(false)
        }
    }

    /** По кнопке 231: служба не ответила. Навигатор уже открыт; голос сам не включаем — микрофон открылся бы через много секунд. */
    fun onPress(ctx: Context, log: (String) -> Unit) {
        val app = ctx.applicationContext
        Thread({
            if (busy.get()) {
                say(app, "Служба доступности EvoDeck уже восстанавливается — нажмите кнопку ещё раз чуть позже")
                return@Thread
            }
            say(app, "Служба доступности EvoDeck не отвечает — проверяю")
            val shell = AdbShell(app)
            val ok = try {
                check(app, "кнопка 231") { shell.ensureAdb(Deadline.after(ADB_MS)) }
            } finally {
                runCatching { shell.close() }
            }
            val text = if (ok) "служба доступности работает — нажмите кнопку ещё раз" else "служба доступности не работает. $MANUAL"
            log("голос: Навигатор: $text")
            say(app, text.replaceFirstChar { it.uppercase() })
        }, "evodeck-a11y-heal").apply { isDaemon = true }.start()
    }

    private fun local(app: Context): Local {
        val h = NaviAccessibilityService.health()
        // При погашенном экране окон может не быть и у здоровой службы.
        val lit = runCatching { (app.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive }.getOrDefault(true)
        return if (h == Local.BLIND && !lit) Local.OK else h
    }

    private fun doCheck(app: Context, reason: String, open: () -> Adb?): Boolean {
        var local = local(app)
        if (local == Local.BLIND) {
            SystemClock.sleep(BLIND_RECHECK_MS)
            local = local(app)
        }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val enabled = NaviMonitor.hasAccess(app)
        // Запись уже в списке — оборванное переключение кто-то довершил, дальше обычный порядок с ограничением частоты.
        if (enabled && prefs.getBoolean(K_PENDING, false)) prefs.edit().putBoolean(K_PENDING, false).apply()
        val pending = prefs.getBoolean(K_PENDING, false)
        if (local == Local.OK) {
            waits = 0
            if (lastNote.isNotEmpty()) note("служба доступности [$reason]: работает")
            lastNote = ""
            return true
        }
        if (!pending && !enabled) {
            note("служба доступности [$reason]: выключена — голос Навигатора и камеры не работают. $MANUAL")
            return false
        }
        val key = "${bootCount(app)}/${BuildConfig.VERSION_CODE}"
        val now = SystemClock.elapsedRealtime()
        val history = A11yRebind.History(prefs.getString(K_KEY, "").orEmpty(), prefs.getInt(K_COUNT, 0), prefs.getLong(K_AT, 0L))
        // Оборванное переключение довершаем без очереди: иначе служба осталась бы выключенной по нашей вине.
        if (!pending && !history.allowed(key, now)) {
            note("служба доступности [$reason]: ${local.text}, недавно уже переключали (${history.count} из ${A11yRebind.History.MAX}) — жду. $MANUAL")
            return false
        }
        val adb = open()
        if (adb == null) {
            note("служба доступности [$reason]: ${local.text}, а root ADB нет — восстановить нечем. $MANUAL")
            return false
        }
        val sys = SelfGrant.naviA11yState(app, adb)
        val action = A11yRebind.decide(local, sys, pending, waits)
        val state = "${local.text}; система: ${sys.text}"
        when (action) {
            Action.NONE -> return true
            Action.WAIT -> {
                waits++
                note("служба доступности [$reason]: $state — жду")
                return awaitAlive(app)
            }
            Action.HINT -> {
                note("служба доступности [$reason]: $state. $MANUAL")
                return false
            }
            Action.REBIND, Action.RESTORE -> Unit
        }
        waits = 0
        val step = SelfGrant.rebindNaviA11y(app, adb, action == Action.RESTORE) { on ->
            // commit: процесс могут убить между «выкл» и «вкл».
            prefs.edit().putBoolean(K_PENDING, on).commit()
        }
        if (step == null) {
            note("служба доступности [$reason]: $state — идёт выдача прав, проверю позже")
            return false
        }
        if (action == Action.REBIND) {
            val h = history.next(key, now)
            prefs.edit().putString(K_KEY, h.key).putInt(K_COUNT, h.count).putLong(K_AT, h.at).apply()
        }
        val done = step.outcome == SelfGrant.Outcome.GRANTED && awaitAlive(app)
        val what = if (action == Action.RESTORE) "вернул запись в список" else "переключил запись EvoDeck в списке служб"
        note(
            "служба доступности [$reason]: $state → " + when {
                done -> "$what, работает"
                step.outcome == SelfGrant.Outcome.GRANTED -> "$what, но служба не поднялась. $MANUAL"
                else -> "восстановить не вышло: ${step.detail}. $MANUAL"
            }
        )
        if (done) lastNote = ""
        return done
    }

    private fun awaitAlive(app: Context): Boolean {
        val until = SystemClock.elapsedRealtime() + CONNECT_WAIT_MS
        while (SystemClock.elapsedRealtime() < until) {
            if (local(app) == Local.OK) return true
            SystemClock.sleep(250)
        }
        return false
    }

    /** Одно и то же состояние — в журнал один раз: хранитель проверяет раз в минуту. */
    private fun note(text: String) {
        val state = text.substringAfter("]: ")
        if (state == lastNote) return
        lastNote = state
        Journal.line(text)
    }

    private fun say(app: Context, text: String) {
        Handler(Looper.getMainLooper()).post { runCatching { Toast.makeText(app, text, Toast.LENGTH_LONG).show() } }
    }

    private fun bootCount(app: Context): Int =
        runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(-1)
}
