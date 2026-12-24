package com.evolute.evodeck.core

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import kotlin.concurrent.thread

/**
 * Просит Seres Launcher перечитать перечень приложений — один раз на каждую установку или
 * обновление EvoDeck (docs/THIRD-PARTY-COMPAT.md, «Перечень приложений Seres Launcher»).
 *
 * Лаунчер хранит перечень в своей базе, а при открытии экрана берёт список из памяти. Систему он
 * спрашивает только при своём старте и по PACKAGE_ADDED/CHANGED/REMOVED, поэтому разовый промах
 * держится до следующего такого события. PACKAGE_CHANGED система рассылает сама, когда приложение
 * меняет состояние СВОЕГО компонента: ни ADB, ни разрешений не нужно, лаунчер не перезапускается.
 *
 * Состояние переключается между DEFAULT и ENABLED: компонент включён в манифесте, поэтому оба
 * значения означают «включён», и ничего, кроме рассылки, не меняется.
 */
object LauncherRefresh {
    const val LAUNCHER = "com.seres.launcher"
    /** Любой компонент, включённый в манифесте. Не HomeActivity: точку входа не трогаем. */
    internal val COMPONENT: Class<*> = UpdateReplacedReceiver::class.java

    private const val PREFS = "launcher_refresh"
    private const val KEY_DONE = "last_update_time"

    /** Дёшево при каждом старте процесса: без новой установки — одно чтение настроек. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        if (!isMainProcess(app)) return
        thread(name = "evodeck-launcher-refresh") {
            runCatching { run(app) }.onFailure {
                runCatching { Journal.attach(app) }
                Journal.line("лаунчер: перечень не обновлён — ${it.message ?: it.javaClass.simpleName}")
            }
        }
    }

    private fun run(app: Context) {
        val pm = app.packageManager
        val updated = pm.getPackageInfo(app.packageName, 0).lastUpdateTime
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!LauncherRefreshPolicy.needed(prefs.getLong(KEY_DONE, 0L), updated)) return
        // Другой лаунчер или его пока не видно: не отмечаем, проверим при следующем старте.
        val launcher = runCatching { pm.getPackageInfo(LAUNCHER, 0) }.getOrNull() ?: return

        val entries = runCatching {
            app.getSystemService(LauncherApps::class.java)
                .getActivityList(app.packageName, Process.myUserHandle()).size
        }.getOrDefault(-1)
        val component = ComponentName(app, COMPONENT)
        // DONT_KILL_APP: процесс живёт дальше, рассылка уходит примерно через секунду.
        pm.setComponentEnabledSetting(
            component,
            LauncherRefreshPolicy.nextState(pm.getComponentEnabledSetting(component)),
            PackageManager.DONT_KILL_APP
        )
        prefs.edit().putLong(KEY_DONE, updated).commit()
        runCatching { Journal.attach(app) }
        Journal.line(LauncherRefreshPolicy.line(launcher.versionName, InstallVerifier.versionCode(launcher), entries))
    }

    private fun isMainProcess(ctx: Context): Boolean {
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        return name == null || name == ctx.packageName
    }
}

/** Чистая часть [LauncherRefresh] (JVM-тесты). */
internal object LauncherRefreshPolicy {
    /** Сравнение на неравенство: часы ГУ могли уйти назад, а обновление всё равно новое. */
    fun needed(done: Long, updated: Long): Boolean = updated > 0L && updated != done

    /** Только DEFAULT <-> ENABLED. То же значение повторно рассылки не даёт, DISABLED недопустим. */
    fun nextState(current: Int): Int =
        if (current == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }

    /** [entries] — сколько точек входа EvoDeck видит система: 0 — дело не в лаунчере, -1 — не прочитано. */
    fun line(version: String?, versionCode: Long, entries: Int): String =
        "лаунчер: запрошено обновление перечня, ${LauncherRefresh.LAUNCHER} ${version ?: "?"} ($versionCode), " +
            "точек входа EvoDeck: ${if (entries < 0) "не прочитано" else entries.toString()}"
}
