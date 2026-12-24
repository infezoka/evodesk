package com.evolute.evodeck.core

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал загрузок головного устройства. Нужен, потому что перезагрузки бывают
 * случайными: по нему видно, сколько их было и когда, и можно сопоставить с логами.
 */
object BootLog {

    private const val FILE = "boots.log"
    private const val MAX_BYTES = 32 * 1024

    fun record(ctx: Context, reason: String) {
        runCatching {
            val f = File(ctx.filesDir, FILE)
            if (f.length() > MAX_BYTES) {
                val tail = f.readLines().takeLast(200)
                f.writeText(tail.joinToString("\n") + "\n")
            }
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val line = buildString {
                append(time)
                append(" | ").append(reason)
                append(" | uptime=").append(SystemClock.elapsedRealtime() / 1000).append("s")
                append(" | build=").append(Build.DISPLAY)
                append(" | fingerprint=").append(Build.FINGERPRINT)
            }
            f.appendText(line + "\n")
        }
    }

    fun tail(ctx: Context, lines: Int = 40): String = runCatching {
        File(ctx.filesDir, FILE).readLines().takeLast(lines).joinToString("\n")
    }.getOrDefault("")
}
