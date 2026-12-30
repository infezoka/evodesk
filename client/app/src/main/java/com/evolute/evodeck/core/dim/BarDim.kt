package com.evolute.evodeck.core.dim

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.EvoDex
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Затемнение верхней/нижней системных панелей SeresSystemUI вместе с экраном.
 *
 * Окна `TopCarSystemBar`/`BottomCarSystemBar` лежат выше `TYPE_APPLICATION_OVERLAY`
 * (2041 / NAVIGATION_BAR_PANEL), поэтому обычный overlay [ScreenDimService] их не
 * закрывает. Нативный хук `evo-bardimhook64.so` в `com.android.systemui` читает
 * `/data/local/tmp/evodeck/bar.dim` (off | 1..99) и ставит alpha = 1 − p/100
 * `LayoutParams.alpha` этих окон (через `WindowManagerGlobal.updateViewLayout`). SystemUI сама
 * возвращает полосам alpha 1 при смене окон; хук v2 правит её до показа кадра, а панели и шторку
 * SystemUI затемняет цветом (`native/bardim/EvoBarDimTask.java`).
 * Файл пишется на месте (хук держит fd открытым), в фоне, последнее значение
 * побеждает; хук ставится через `evo-bardim-apply.sh on` не чаще раза в 10 с.
 *
 * Работает только при доступном root-ADB; без него контент всё равно затемняется
 * overlay'ем, панели остаются штатными.
 */
object BarDim {
    private const val SCRIPT = "evo-bardim-apply.sh"
    private const val DIR = "/data/local/tmp/evodeck"
    private const val FILE = "$DIR/bar.dim"
    private const val ENSURE_INTERVAL_MS = 10_000L
    private const val KEEP_INTERVAL_MS = 60_000L

    private val latest = AtomicInteger(-2) // -2 — ещё ничего не отправляли
    private val sent = AtomicInteger(-2)
    private val worker = AtomicBoolean(false)
    private val ensureBusy = AtomicBoolean(false)
    private val lastEnsured = AtomicLong(0L)
    @Volatile private var lastKeeperAt = 0L
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "evodeck-bardim").apply { isDaemon = true }
    }

    /** p = 0..99 (0 — выключено, панели возвращаются к alpha 1.0). Можно с любого потока. */
    fun apply(ctx: Context, percent: Int) {
        val app = ctx.applicationContext
        val p = ScreenDim.clamp(percent)
        val value = if (ScreenDim.isActive(p)) p else 0
        latest.set(value)
        schedule(app)
        if (value > 0) ensureAsync(app)
    }

    private fun schedule(app: Context) {
        if (!worker.compareAndSet(false, true)) return
        executor.execute {
            var failed = false
            var tried = -2
            try {
                while (true) {
                    val want = latest.get()
                    if (want == sent.get()) break
                    tried = want
                    val ok = runCatching {
                        // Пишем НА МЕСТЕ: хук держит файл открытым (inode не подменять).
                        Applier.shell(app, writeCommand(want), Deadline.after(8_000))
                    }.isSuccess
                    if (!ok) {
                        // Нет ADB: значение НЕ считаем отправленным — следующий apply()
                        // повторит запись (иначе панели оставались бы в старом состоянии
                        // до смены процента). Без busy-loop: повтор только по новому apply.
                        failed = true
                        break
                    }
                    if (want > 0) ensureAgent(app)
                    sent.set(want)
                }
            } finally {
                worker.set(false)
            }
            // Значение могло прийти между проверкой и сбросом флага — дообрабатываем.
            // После отказа — только если значение уже другое: то же самое повторит [ensureAsync].
            val now = latest.get()
            if (now != sent.get() && (!failed || now != tried)) schedule(app)
        }
    }

    /**
     * Слоя нет, но `bar.dim` мог остаться от прошлого процесса или загрузки: ГУ выключили при затемнении. Хук поднимает и
     * «Полный экран» — тогда полосы стали бы тёмными без слоя.
     */
    fun clearLeftover(ctx: Context) {
        if (latest.compareAndSet(-2, 0)) schedule(ctx.applicationContext)
    }

    /** Текст для bar.dim: off | 1..99. */
    internal fun valueText(percent: Int): String =
        if (percent <= 0) "off" else ScreenDim.clamp(percent).toString()

    /** Shell-команда записи bar.dim на месте (тот же inode, хук держит fd). */
    internal fun writeCommand(percent: Int): String {
        val text = valueText(percent)
        return "mkdir -p $DIR $DIR/run; " +
            "[ -f $FILE ] || : > $FILE; " +
            "printf '%s' '$text' > $FILE; chmod 666 $FILE"
    }

    private fun ensureAgent(app: Context) {
        if (ensureBusy.get()) return
        val now = SystemClock.elapsedRealtime()
        if (lastEnsured.get() != 0L && now - lastEnsured.get() < ENSURE_INTERVAL_MS) return
        if (!ensureBusy.compareAndSet(false, true)) return
        lastEnsured.set(now)
        try {
            Applier.applyScript(app, SCRIPT, "on")
            EvoDex.refusals.note("bardim", null)
        } catch (t: Throwable) {
            EvoDex.refusals.note("bardim", t.message ?: t.javaClass.simpleName)
        } finally {
            ensureBusy.set(false)
        }
    }

    /**
     * Периодическая проверка/подъём хука, пока затемнение включено (из keeper).
     * После перезапуска SystemUI или пересоздания окон хук ставится заново.
     */
    fun ensureAsync(ctx: Context) {
        // Запись не прошла (не было ADB): повторить, в том числе «off» — иначе полосы остались бы тёмными.
        if (latest.get() != sent.get()) schedule(ctx.applicationContext)
        val now = SystemClock.elapsedRealtime()
        if (lastKeeperAt != 0L && now - lastKeeperAt < KEEP_INTERVAL_MS) return
        if (ensureBusy.get()) return
        val app = ctx.applicationContext
        if (!ScreenDim.isActive(ScreenDim.load(app))) return
        lastKeeperAt = now
        Thread({
            ensureAgent(app)
        }, "evodeck-bardim-ensure").apply { isDaemon = true }.start()
    }
}
