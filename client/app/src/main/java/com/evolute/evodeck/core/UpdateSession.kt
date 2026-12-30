package com.evolute.evodeck.core

import android.content.Context
import com.evolute.evodeck.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Единая точка запуска OTA (Dashboard):
 * прогресс в [state] (процессный, переживает пересоздание Activity), уведомление
 * с прогресс-баром ([UpdateProgressNotifier]) и строки в [Journal] без спама.
 * Сам цикл — [Updater.runUpdate]. См. docs/OTA.md.
 */
object UpdateSession {
    private val _state = MutableStateFlow<UpdateState?>(null)
    /** null — обновление не идёт; терминальное состояние (DONE/ERROR) держится до [acknowledge]. */
    val state: StateFlow<UpdateState?> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Маркер «ставим сами себя» — по нему MY_PACKAGE_REPLACED перезапускает Dashboard. */
    private const val MARKER = "update-pending.txt"
    private const val MARKER_TTL_MS = 15 * 60_000L

    val isRunning: Boolean get() = running.get()

    /** Запуск в процессном scope (не lifecycleScope): поворот/закрытие экрана не рвёт обновление. */
    fun start(ctx: Context, adbShell: AdbShell, source: String, versionHint: String? = null): Boolean {
        // Захват флага здесь же, атомарно: раньше два быстрых нажатия оба проходили
        // проверку running.get(), и второй запуск падал «обновление уже идёт» с ERROR.
        if (!running.compareAndSet(false, true)) return false
        try {
            scope.launch { runCatching { runClaimed(ctx, adbShell, source, versionHint) } }
        } catch (t: Throwable) {
            running.set(false)
            throw t
        }
        return true
    }

    /** Синхронный цикл (вызывать не из UI-потока). Возвращает статус или кидает IOException. */
    @Throws(IOException::class)
    fun run(ctx: Context, adbShell: AdbShell, source: String, versionHint: String? = null): String {
        if (!running.compareAndSet(false, true)) throw IOException("обновление уже идёт")
        return runClaimed(ctx, adbShell, source, versionHint)
    }

    /** Цикл при уже захваченном [running]; флаг снимается в finally. */
    private fun runClaimed(ctx: Context, adbShell: AdbShell, source: String, versionHint: String?): String {
        val app = ctx.applicationContext
        val notifier = UpdateProgressNotifier(app)
        val throttle = ProgressThrottle(THROTTLE_MS)
        val gate = JournalGate(10)
        var version = versionHint ?: "?"
        var last = UpdateState(version, UpdateStage.DOWNLOAD, source = source)

        fun publish(s: UpdateState, force: Boolean = false) {
            last = s
            if (gate.shouldLog(s.stage, s.percent)) Journal.line(UpdateProgressFormat.journalLine(s))
            if (force || throttle.shouldEmit(s.stage, s.percent, System.currentTimeMillis())) {
                _state.value = s
                notifier.show(s)
            }
        }

        return try {
            publish(last, force = true)
            val res = Updater.runUpdate(
                adbShell, app.cacheDir, app,
                onLatest = { info ->
                    version = info.versionName
                    publish(last.copy(version = version), force = true)
                }
            ) { stage, done, total ->
                val st = UpdateStage.of(stage)
                if (st == UpdateStage.INSTALL) {
                    writeMarker(app, version)
                    // Замена пакета убивает процесс — дописать журнал до этого.
                    publish(UpdateState(version, st, done, total, source = source), force = true)
                    runCatching { Journal.flushNow() }
                } else {
                    publish(UpdateState(version, st, done, total, source = source))
                }
            }
            // Уже последняя версия / процесс пережил установку — маркер перезапуска не нужен.
            if (!res.startsWith("установлено")) clearMarker(app)
            publish(UpdateState(version, UpdateStage.DONE, message = res.take(120), source = source), force = true)
            res
        } catch (t: Throwable) {
            // Установка могла ещё пройти: маркер нужен, чтобы новая версия открылась сама.
            if (t !is InstallPending) clearMarker(app)
            publish(UpdateState(version, UpdateStage.ERROR, message = t.message ?: t.javaClass.simpleName, source = source), force = true)
            if (t is IOException) throw t else throw IOException(t.message ?: t.javaClass.simpleName, t)
        } finally {
            running.set(false)
        }
    }

    /** UI показал итог — убрать терминальное состояние. */
    fun acknowledge() {
        val s = _state.value
        if (s == null || s.finished) _state.value = null
    }

    /**
     * Вызывается из [UpdateReplacedReceiver] после замены пакета:
     * убирает зависшее ongoing-уведомление, пишет журнал. true — если ставили сами
     * (маркер свежий) и стоит перезапустить Dashboard.
     */
    fun onPackageReplaced(ctx: Context): Boolean {
        val app = ctx.applicationContext
        val f = File(app.filesDir, MARKER)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < MARKER_TTL_MS
        runCatching { f.delete() }
        if (fresh) {
            Journal.line("Обновление ${BuildConfig.VERSION_NAME}: установлено, перезапуск EvoDeck")
            UpdateProgressNotifier(app).installed(BuildConfig.VERSION_NAME)
        } else {
            UpdateProgressNotifier(app).cancel()
        }
        return fresh
    }

    /** Новый процесс без идущего обновления — снять «осиротевшее» ongoing-уведомление. */
    fun clearStaleNotification(ctx: Context) {
        if (!running.get()) UpdateProgressNotifier(ctx).cancel()
    }

    private fun writeMarker(ctx: Context, version: String) {
        runCatching { File(ctx.filesDir, MARKER).writeText(version) }
    }

    private fun clearMarker(ctx: Context) {
        runCatching { File(ctx.filesDir, MARKER).delete() }
    }

    private const val THROTTLE_MS = 300L
}
