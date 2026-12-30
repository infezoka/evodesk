package com.evolute.evodeck.core.cluster

import android.content.Context
import com.evolute.evodeck.core.CarModeBridge
import com.evolute.evodeck.core.quick.BrightnessWrite

/**
 * Яркость основной (штатной QNX) приборной панели: ключ SeresPlatformAdapter
 * `ID_IC_BRIGHTNESS` 0…100 через [CarModeBridge] (прямой binder, без ADB и root).
 *
 * Шкала проверена на машине 20.12.2026 прежней схемой с агентом; нынешний путь — нет
 * (`docs/CLUSTER-DIM.md`). Шкала 0…100 (как в штатном меню яркости приборки);
 * 100 — штатная максимальная яркость, меньше — темнее.
 */
object ClusterDim {
    const val PREFS = "evodeck_cluster_dim"
    const val KEY_PERCENT = "percent"
    const val MIN_PERCENT = 0
    const val MAX_PERCENT = 100
    const val DEFAULT_PERCENT = 100
    /** Нижняя граница ползунка на главном: случайный свайп не должен погасить приборку. */
    const val SLIDER_MIN_PERCENT = 10
    val PRESETS = listOf(10, 25, 50, 75, 100)

    fun clamp(raw: Int): Int = raw.coerceIn(MIN_PERCENT, MAX_PERCENT)
    fun clamp(raw: Float): Int = clamp(raw.toInt())

    fun load(ctx: Context): Int = clamp(
        ctx.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getInt(KEY_PERCENT, DEFAULT_PERCENT)
    )

    fun save(ctx: Context, percent: Int) {
        val p = clamp(percent)
        ctx.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_PERCENT, p).apply()
    }

    /** Разбор ответа агента: `cluster 100 -> 50 now=50 ret=null` → 50. */
    fun parseNow(out: String): Int? =
        Regex("""\bnow=(\d{1,3})\b""").find(out)?.groupValues?.get(1)?.toIntOrNull()?.let(::clamp)

    /**
     * Ответ `cluster get`: `APPLY_OK evo-carmode cluster 70 now=70` → 70. Если адаптер промолчал,
     * мост подставляет `now=100` при пустом значении — это не факт, возвращаем null.
     */
    fun parseRead(out: String): Int? =
        Regex("""\bcluster (\d{1,3}) now=""").find(out)?.groupValues?.get(1)?.toIntOrNull()?.let(::clamp)

    /** Яркость приборки с самой машины (IO); null — адаптер не ответил. */
    fun read(ctx: Context): Int? = runCatching { parseRead(CarModeBridge.send(ctx, "cluster get")) }.getOrNull()

    /** [apply] с итогом для карточки: успех только по прочитанному значению. IO. */
    fun applyChecked(ctx: Context, percent: Int): BrightnessWrite {
        val p = clamp(percent)
        val (fail, back) = write(ctx, p)
        if (fail != null) return BrightnessWrite(back, "$NAME: ${failText(fail)}")
        return BrightnessWrite.confirm(NAME, p, back)
    }

    private const val NAME = "Приборка"

    /** «APPLY_FAIL evo-carmode cluster сервис недоступен» → «сервис недоступен». */
    fun failText(raw: String): String =
        raw.removePrefix("APPLY_FAIL evo-carmode").trim().removePrefix("cluster").trim().ifBlank { "нет ответа" }

    sealed class Result {
        data class Ok(val percent: Int) : Result()
        data class Failed(val message: String) : Result()
    }

    /** Применить яркость к приборке (вызывать из IO). Значение сохраняется только при успехе. */
    fun apply(ctx: Context, percent: Int): Result {
        val p = clamp(percent)
        val (fail, back) = write(ctx, p)
        return if (fail != null) Result.Failed(fail) else Result.Ok(back ?: p)
    }

    /** Одна запись за раз: ручной выбор и [ClusterDimKeeper] не перебивают друг друга. */
    internal val lock = Any()

    /** Текст отказа (null — принято) и прочитанное значение (null — адаптер молчит). */
    private fun write(ctx: Context, p: Int): Pair<String?, Int?> = synchronized(lock) {
        val out = runCatching { CarModeBridge.send(ctx, "cluster $p") }
            .getOrElse { return@synchronized (it.message ?: "ошибка") to null }
        if (!out.startsWith("APPLY_OK")) {
            return@synchronized out.ifBlank { "нет ответа" }.take(90) to read(ctx)
        }
        val back = settle(p, { read(ctx) }, { Thread.sleep(SETTLE_STEP_MS) })
        // Это и есть цель, которую вернут после смены режима езды.
        save(ctx, back ?: p)
        null to back
    }

    private const val SETTLE_STEP_MS = 300L
    private const val SETTLE_TRIES = 6

    /**
     * Адаптер сразу после записи отдаёт СТАРОЕ значение (логи 1.118: `cluster 75 -> 10 now=75`, через
     * 4 с — `10`). Ждём, пока прочитается [target], до ~1,5 с; иначе возвращаем последнее прочитанное.
     */
    internal fun settle(target: Int, read: () -> Int?, pause: () -> Unit): Int? {
        var last: Int? = null
        for (i in 0 until SETTLE_TRIES) {
            if (i > 0) pause()
            last = read()
            if (last == target) return last
        }
        return last
    }

    /** Затемнение, выбранное в EvoDeck; null — не выбирали или штатные 100 %. */
    fun target(ctx: Context): Int? {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (p.contains(KEY_PERCENT)) load(ctx).takeIf { it < MAX_PERCENT } else null
    }

    fun label(percent: Int): String = "${clamp(percent)}%"
}
