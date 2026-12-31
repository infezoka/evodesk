package com.evolute.evodeck.core

import android.content.Context

/** Явный диагностический тумблер подробных логов root-скриптов (по умолчанию выкл.). */
object ScriptLogs {
    const val FEATURE_ID = "script_logs"
    private const val PREFS = "evodeck_scripts"
    private const val KEY = "detailed_logs"
    private const val FLAG = "/data/local/tmp/evodeck/run/script-log.on"

    fun isEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, false)

    internal fun ackOk(out: String?): Boolean =
        out?.lineSequence()?.any { it.trim() == "EVO_OK" } == true

    fun setEnabled(ctx: Context, on: Boolean): Boolean {
        val app = ctx.applicationContext
        val cmd = if (on) {
            "mkdir -p /data/local/tmp/evodeck/run 2>/dev/null; : > $FLAG; chmod 666 $FLAG; " +
                "if [ -f $FLAG ]; then echo EVO_OK; else echo EVO_FAIL; fi"
        } else {
            "rm -f $FLAG; if [ ! -e $FLAG ]; then echo EVO_OK; else echo EVO_FAIL; fi"
        }
        val out = runCatching { Applier.shell(app, cmd, Deadline.after(5_000L)) }.getOrNull()
        if (!ackOk(out)) return false
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY, on).apply()
        return true
    }
}
