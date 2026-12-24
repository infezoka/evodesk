package com.evolute.evodeck.core.speedup

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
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
 * Зависшие команды самого ускорителя скрипт снимает отдельно от починки (`stuck`/`reaped`): приложение ждёт каждую
 * 120 с, и его кнопки всё это время молчат. Сам он об этом не пишет, поэтому говорим мы: строка в журнале и, если
 * его экран впереди, всплывающее сообщение ([told]).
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
    /** Два запроса прав, три шкалы анимации и запас. */
    private const val STUCK_ROUNDS = 8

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
            var front = false
            for (round in 0 until STUCK_ROUNDS) {
                val checked = run(shell, "check")
                report(app, reason, checked)
                front = front || SpeedupKeepPolicy.inFront(checked)
                // Пока шла проверка, функцию могли выключить.
                if (!policy.record(checked, SystemClock.elapsedRealtime()) || !enabled(app)) return
                val repaired = run(shell, "ensure")
                report(app, reason, repaired)
                policy.record(repaired, SystemClock.elapsedRealtime())
                if (!SpeedupKeepPolicy.reaped(repaired)) return
                told(app, front)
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

    /** Команду сняли: пишем в журнал, а на экран — только если человек сейчас в ускорителе. */
    private fun told(app: Context, front: Boolean) {
        if (!policy.notice(SystemClock.elapsedRealtime())) return
        Journal.line(SpeedupKeepPolicy.REAPED_TEXT)
        if (!front) return
        Handler(Looper.getMainLooper()).post {
            runCatching { Toast.makeText(app, SpeedupKeepPolicy.REAPED_TEXT, Toast.LENGTH_LONG).show() }
        }
    }

    /** Только смена состояния: иначе одна и та же ошибка заняла бы весь журнал. */
    private fun report(app: Context, reason: String, o: SpeedupKeepPolicy.Outcome) {
        if (o.line == lastLogged) return
        lastLogged = o.line
        // Причина пропуска — только в свой файл: по ней видно, почему на другой машине не вмешались.
        log(app, "$reason: ${o.line}")
        val why = SpeedupKeepPolicy.explain(o)
        // Снятые команды — в [told]: их бывает несколько подряд.
        if (SpeedupKeepPolicy.stuckOrReaped(o)) return
        if (o.kind == SpeedupKeepPolicy.Kind.SKIP && why == null) return
        Journal.line("speedup: ${o.line}" + if (why == null) "" else " — $why")
    }

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "speedup-keep.log")
            if (f.length() > LOG_MAX) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}
