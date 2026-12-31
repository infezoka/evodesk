package com.evolute.evodeck.core

import android.content.Context

/** Явный диагностический тумблер подробных логов root-скриптов (по умолчанию выкл.). */
object ScriptLogs {
    private const val PREFS = "evodeck_scripts"
    private const val KEY = "detailed_logs"
    private const val FLAG = "/data/local/tmp/evodeck/run/script-log.on"

    fun isEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)

    fun setEnabled(ctx: Context, on: Boolean): Boolean {
        val app = ctx.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        val cmd = if (on) {
            "mkdir -p /data/local/tmp/evodeck/run 2>/dev/null; : > $FLAG; chmod 666 $FLAG"
        } else {
            "rm -f $FLAG"
        }
        return runCatching { Applier.shell(app, cmd, Deadline.after(5_000L)) }.isSuccess
    }
}
