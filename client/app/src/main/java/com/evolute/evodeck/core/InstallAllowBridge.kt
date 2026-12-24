package com.evolute.evodeck.core

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.evolute.evodeck.core.keep.KeeperPlan
import com.evolute.evodeck.core.power.PowerGate
import java.io.File
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Установка APK из «неизвестных источников» (сторонние установщики): `evo-installallow-apply.sh` подкладывает
 * bind-mount копию `/vendor/etc/data/install_config.json` с разрешённой установкой, см. docs/APK-INSTALL.md.
 *
 * Тумблер `features/f_install_allow`, по умолчанию ВКЛ: после установки ничего
 * настраивать не нужно. Mount живёт до перезагрузки; возвращается при загрузке ([BootReceiver]), открытии EvoDeck и
 * перед выбором APK. Повтор дешёвый: скрипт видит, что mount на месте.
 */
object InstallAllowBridge {

    const val FEATURE_ID = "install_allow"
    const val SCRIPT = "evo-installallow-apply.sh"
    const val PREF_FILE = "features"
    const val PREF_KEY = "f_$FEATURE_ID"
    const val DEFAULT_ON = true

    /** Не чаще: открытие экрана/события (boot идёт без ограничения). */
    const val MIN_INTERVAL_MS = 30_000L

    private const val LOG_MAX = 32 * 1024L

    @Volatile private var lastEnsureAt = 0L
    @Volatile private var running = false

    /** На загрузке сходятся BootReceiver, открытие EvoDeck и хранитель: ставит один, остальным делать нечего. */
    private val gate = ReentrantLock()
    /** Скрипт подтвердил монтирование. Пропадёт — увидит проба хранителя. */
    @Volatile private var confirmed = false
    @Volatile private var lastLogged = ""

    fun isEnabled(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        return InstallAllowPolicy.enabledFrom(if (p.contains(PREF_KEY)) p.getBoolean(PREF_KEY, DEFAULT_ON) else null)
    }

    /** Синхронно: поставить агент, если тумблер включён. Ошибки — в `files/installallow-bridge.log`. */
    fun ensure(ctx: Context, reason: String, adbShell: AdbShell? = null, deadline: Deadline = Deadline.NONE): String? {
        val app = ctx.applicationContext
        if (!isEnabled(app) || !isMainProcess(app)) return null
        if (!gate.tryLock()) return null
        try {
            if (InstallAllowPolicy.redundant(reason, confirmed)) return null
            lastEnsureAt = SystemClock.elapsedRealtime()
            val line = runCatching {
                KeeperPlan.applyUnlessOff(
                    { isEnabled(app) },
                    { if (adbShell != null) adbShell.apply(deadline, SCRIPT, "on") else Applier.applyScript(app, SCRIPT, "on") },
                    { Applier.applyScript(app, SCRIPT, "off") }
                ) ?: return null
            }.fold({ out -> out.lines().lastOrNull { it.isNotBlank() } ?: "error: ?" }, { "error: ${it.message ?: "?"}" })
            confirmed = line.startsWith("APPLY_OK")
            // Одно и то же «(mounted)» на каждое открытие вытесняло из журнала всё остальное.
            if (line != lastLogged) log(app, "$reason: ${line.take(200)}")
            lastLogged = line
            return line
        } finally {
            gate.unlock()
        }
    }

    /** Асинхронно и с ограничением частоты (не чаще [MIN_INTERVAL_MS], один поток). */
    fun ensureAsync(ctx: Context, reason: String) {
        val app = ctx.applicationContext
        if (InstallAllowPolicy.redundant(reason, confirmed)) return
        if (!InstallAllowPolicy.shouldEnsure(isEnabled(app), running, lastEnsureAt,
                SystemClock.elapsedRealtime(), MIN_INTERVAL_MS,
                PowerGate.screenOnFlow.value)) return
        if (!isMainProcess(app)) return
        running = true
        lastEnsureAt = SystemClock.elapsedRealtime()
        thread(name = "evodeck-installallow", isDaemon = true) {
            try {
                ensure(app, reason)
            } finally {
                running = false
            }
        }
    }

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }

    private fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.filesDir, "installallow-bridge.log")
            if (f.length() > LOG_MAX) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }
}

/** Чистая логика [InstallAllowBridge] (тесты без Android). */
object InstallAllowPolicy {

    /** Нет сохранённого значения — включено. */
    fun enabledFrom(stored: Boolean?): Boolean = stored ?: InstallAllowBridge.DEFAULT_ON

    /**
     * Монтирование живёт до перезагрузки, а пропажу раз в минуту видит проба хранителя: после подтверждения открытие
     * EvoDeck и загрузка скрипт больше не запускают. Остальные причины (хранитель, выбор APK) — запускают всегда.
     */
    fun redundant(reason: String, confirmed: Boolean): Boolean = confirmed && (reason == "home" || reason == "boot")

    fun shouldEnsure(enabled: Boolean, running: Boolean, lastAt: Long, now: Long, minIntervalMs: Long,
                     screenOn: Boolean = true): Boolean =
        enabled && screenOn && !running && (lastAt <= 0L || now - lastAt >= minIntervalMs)
}
