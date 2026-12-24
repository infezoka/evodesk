package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Test

/** Форматирование времени для медиа-карточки (локальный плеер из памяти удалён). */
class MediaTimeTest {

    @Test
    fun durationFormatsMinutesAndHours() {
        assertEquals("00:00", formatDuration(0L))
        assertEquals("00:07", formatDuration(7_000L))
        assertEquals("01:05", formatDuration(65_000L))
        assertEquals("59:59", formatDuration(3_599_000L))
        assertEquals("1:00:00", formatDuration(3_600_000L))
        assertEquals("1:02:03", formatDuration(3_723_000L))
        assertEquals("00:01", formatDuration(1_999L))
        assertEquals("00:00", formatDuration(-5_000L))
    }
}
