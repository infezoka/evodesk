package com.evolute.evodeck.core

import java.util.Locale

/** `mm:ss`; для файлов длиннее часа — `h:mm:ss`. Отрицательное время — `00:00`. */
fun formatDuration(ms: Long): String {
    val total = ms.coerceAtLeast(0L) / 1_000L
    val h = total / 3_600L
    val m = (total % 3_600L) / 60L
    val s = total % 60L
    return if (h > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}
