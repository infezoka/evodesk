package com.evolute.evodeck.core.speedup

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.power.PowerGate
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Совместимость с ускорителем карт (`PKG`).
 *
 * На загрузке speedup-приложение запускает `maps-speedup.sh --prepare`, который
 * вызывает `settings put ...` из root-ADB. На F515 `cmd settings` из su-домена
 * под Enforcing зависает/падает, поэтому их автозапуск не доходит до конца:
 * `speedup_active_boot` остаётся от прошлой загрузки, watchdog не стартует,
 * RuntimeService и ClusterNaviService не поднимаются, ускорение и миникарта
 * пропадают до ручного перезапуска приложения.
 *
 * Скрипт [SCRIPT] сначала только проверяет (`check`), и лишь после двух одинаковых находок
 * подряд и не раньше 90 с после загрузки ([SpeedupKeepPolicy]) чинит (`ensure`): иначе мы
 * остановили бы speedup посреди его штатного старта (HomeActivity.onResume запускает
 * FeatureKeeper уже на ~10-й секунде). Пока жив его BootService (до 6 мин от загрузки),
 * ensure приложение не останавливает и только поднимает watchdog.
 *
 * При расхождении `speedup_active_boot` с `boot_count` или отсутствии этой записи скрипт
 * выставляет текущий boot_count в device-protected prefs, запускает watchdog
 * и foreground-сервисы speedup через shell-домен (без permissive и без
 * `settings`). Если ускорение выключено (`status-speedup != on`) или в этой загрузке нажата
 * его кнопка «Выключить» (`cluster_suspended_boot`) — не вмешивается.
 * `autostart=false` не пропуск: ensure ставит autostart=true в prefs (явного тумблера в
 * EvoDeck нет) вместе с починкой speedup_active_boot, но ради него одного не останавливает.
 * Пока чинить рано (его автозапуск, открытый экран), зовём режим `watch`: он поднимает только watchdog и приложение не остановит,
 * даже если экран закрыли в этот миг.
 * Зависшие команды самого ускорителя скрипт снимает отдельно от починки (`SPEEDUP_STUCK`/`SPEEDUP_REAPED`): приложение
 * ждёт каждую 120 с, и его кнопки всё это время молчат. Сам он об этом не пишет, поэтому говорим мы: строка в журнале и,
 * если его экран впереди, всплывающее сообщение — одно за загрузку ([told]). Пока этот экран открыт, смотрим каждые 8 с, а не раз в минуту.
 * Вмешательство целиком отключается ключом [PREF_KEY] в prefs `features`.
 */
object SpeedupKeep {
    const val PKG = "su.dsr.f515.ymaps_speedup_native"
    const val SCRIPT = "evo-speedup-keep.sh"

    /** Выключатель в prefs `features` (по умолчанию включено): без него вмешательство не снять. */
    const val PREF_KEY = "f_speedup_keep"

    private const val LOG_MAX = 32 * 1024L
    /** Срок одного запуска скрипта: сам скрипт укладывает ensure в 80 с. */
    private const val RUN_DEADLINE_MS = 100_000L
    /** Проверок подряд, когда экран ускорителя не впереди: два запроса прав, три шкалы анимации и запас. */
    private const val STUCK_ROUNDS = 8
    /** Свой файл: загрузка, в которую сообщение на экране уже показали. Переживает перезапуск процесса. */
    private const val PREFS = "speedup_keep"
    private const val KEY_TOAST_BOOT = "toast_boot"

    private val policy = SpeedupKeepPolicy()
    private val running = AtomicBoolean(false)
    @Volatile private var lastLogged = ""

    fun enabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences("features", Context.MODE_PRIVATE)
            .getBoolean(PREF_KEY, true)

    /** Проверка в фоне; когда пора и нужно ли вмешиваться — решает [SpeedupKeepPolicy]. */
    fun ensureAsync(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        if (!enabled(app)) return
        if (!policy.due(SystemClock.elapsedRealtime())) return
        if (!running.compareAndSet(false, true)) return
        runCatching {
            Thread({
                try {
                    step(app, reason)
                } finally {
                    running.set(false)
                }
            }, "evodeck-speedup").apply { isDaemon = true }.start()
        }.onFailure { running.set(false) }
    }

    private fun step(app: Context, reason: String) {
        // Второй вызывающий мог пройти проверку до того, как первый записал результат.
        if (!policy.due(SystemClock.elapsedRealtime())) return
        // Свой экземпляр AdbShell: запуск со сроком закрывает кэшированную сессию экземпляра,
        // а общий Applier оборвал бы чужой идущий вызов.
        val shell = AdbShell(app)
        try {
            // Хранитель тикает раз в минуту, а зависшие команды идут одна за другой — дожимаем их в одном заходе.
            // Экран ускорителя открыт — остаёмся, пока его не закроют: команда виснет сразу за нажатием кнопки.
            var rounds = 0
            while (true) {
                val started = SystemClock.elapsedRealtime()
                val checked = run(shell, "check")
                // Пока шла проверка, функцию могли выключить. До record: иначе попытка починки пропала бы зря.
                if (!enabled(app)) return
                report(app, reason, checked)
                var last = checked
                // Срок следующей проверки — от начала этой: проверка под нагрузкой идёт секунды, и шаг хранителя (60 с) пропускался бы.
                // После ошибки — от конца: сама попытка могла идти дольше паузы.
                val act = policy.record(
                    checked,
                    if (checked.kind == SpeedupKeepPolicy.Kind.FAIL) SystemClock.elapsedRealtime() else started
                )
                if (act) {
                    last = run(shell, SpeedupKeepPolicy.mode(checked).arg)
                    report(app, reason, last)
                    policy.record(last, SystemClock.elapsedRealtime())
                    if (SpeedupKeepPolicy.reaped(last)) told(app, last, SpeedupKeepPolicy.inFront(checked))
                }
                if (!SpeedupKeepPolicy.again(checked, last) || !PowerGate.screenOnFlow.value) return
                rounds = if (SpeedupKeepPolicy.inFront(checked)) 0 else rounds + 1
                if (rounds >= STUCK_ROUNDS) return
                Thread.sleep(SpeedupKeepPolicy.STUCK_MS)
            }
        } finally {
            runCatching { shell.close() }
        }
    }

    private fun run(shell: AdbShell, mode: String): SpeedupKeepPolicy.Outcome =
        SpeedupKeepPolicy.parse(
            try {
                shell.apply(Deadline.after(RUN_DEADLINE_MS), SCRIPT, mode)
            } catch (t: Throwable) {
                t.message ?: t.javaClass.simpleName
            }
        )

    /** Команду сняли: подробности — в журнал, а на экран — раз за загрузку и только если человек сейчас в ускорителе. */
    private fun told(app: Context, o: SpeedupKeepPolicy.Outcome, front: Boolean) {
        policy.reapedLine(o, SystemClock.elapsedRealtime())?.let { Journal.line(it) }
        if (!front) return
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val boot = runCatching { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
        if (!policy.toast(boot, prefs.getInt(KEY_TOAST_BOOT, -1))) return
        if (boot != null) prefs.edit().putInt(KEY_TOAST_BOOT, boot).apply()
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(app, SpeedupKeepPolicy.TOAST_TEXT, Toast.LENGTH_LONG).show() }
        }
    }

    /** Только смена состояния: иначе одна и та же ошибка заняла бы весь журнал. */
    private fun report(app: Context, reason: String, o: SpeedupKeepPolicy.Outcome) {
        // Экран открыли или закрыли — не новое состояние; для расхождения — новое: от экрана зависит, чинить ли сейчас.
        val state = SpeedupKeepPolicy.state(o)
        val line = if (o.kind == SpeedupKeepPolicy.Kind.DRIFT && SpeedupKeepPolicy.inFront(o)) "$state front=1" else state
        if (line == lastLogged) return
        lastLogged = line
        // Причина пропуска — только в свой файл: по ней видно, почему на другой машине не вмешались.
        log(app, "$reason: ${o.line}" + SpeedupKeepPolicy.explain(o)?.let { " — $it" }.orEmpty())
        policy.journal(o)?.let { Journal.line(it) }
    }

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "speedup-keep.log")
            if (f.length() > LOG_MAX) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}
