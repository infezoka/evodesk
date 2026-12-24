package com.evolute.evodeck.core

import android.content.Context

/**
 * Последний реально игравший плеер между запусками процесса EvoDeck (обновление, LMK, ребут). Без этого
 * после перезапуска «играть» выбирало бы любую сессию на паузе или поднимало Яндекс Музыку.
 * Решение о свежести — чистая логика, JVM-тесты.
 */
object LastPlayer {
    data class Saved(val pkg: String, val atWallMs: Long)

    /** Старше — «вчерашний» плеер, продолжать его неожиданно. */
    const val FRESH_MS = 12 * 60 * 60_000L

    /** Пока плеер играет, время на диске обновляем не чаще. */
    const val SAVE_EVERY_MS = 60_000L

    /** Часы ГУ после загрузки стоят на 1970: такое время не пишем и по нему не судим. */
    private const val CLOCK_SANE_MS = 1_700_000_000_000L

    private const val FILE = "media_last"

    /** Пакет, если запись свежая. Время в будущем (часы перевели назад) — не верим. */
    fun fresh(s: Saved?, nowWallMs: Long): String? =
        s?.takeIf { nowWallMs >= CLOCK_SANE_MS && nowWallMs - it.atWallMs in 0..FRESH_MS }?.pkg

    fun shouldSave(prev: Saved?, pkg: String, nowWallMs: Long): Boolean =
        nowWallMs >= CLOCK_SANE_MS && CallResumeLogic.isPlayer(pkg) &&
            (prev == null || prev.pkg != pkg || nowWallMs - prev.atWallMs !in 0 until SAVE_EVERY_MS)

    fun load(ctx: Context): Saved? = runCatching {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        p.getString("pkg", null)?.let { Saved(it, p.getLong("at", 0L)) }
    }.getOrNull()

    fun save(ctx: Context, s: Saved) {
        runCatching {
            ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
                .putString("pkg", s.pkg).putLong("at", s.atWallMs).apply()
        }
    }
}
