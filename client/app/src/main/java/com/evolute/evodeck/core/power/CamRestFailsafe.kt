package com.evolute.evodeck.core.power

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.feature.FeatureCatalog
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Страховка тумблера «Сон без перезагрузки» (`evo-camrest.sh`).
 *
 * Watcher сам поднимает `evs_driver`/`ais_v4l2_proxy` на ACC on (`state:0`/`state:2` или
 * `mWakefulness=Awake`). Если он умер посреди сна, камеры остались бы погашенными до
 * следующего холодного старта. Поэтому на `SCREEN_ON` (только при включённом тумблере)
 * через [DELAY_MS] — один root-вызов `evo-camrest.sh ensure`: если сервисы не `running`, висит
 * маркер «остановлено нами» или не работает регистратор (`com.seres.dvr`/DvrService), скрипт
 * запускает фоновый `recover` и сразу отвечает. Watcher не трогает.
 *
 * Без wakelock'ов и таймеров: обычный поток, один вызов на событие, повтор подавлен —
 * в том числе между процессами (основной и `:cluster`), см. [DEDUP_MS].
 */
object CamRestFailsafe {

    const val SCRIPT = "evo-camrest.sh"
    const val ENSURE = "ensure"

    /** Даём watcher'у отработать первым, чтобы не дублировать запуск регистратора. */
    const val DELAY_MS = 8_000L

    /**
     * Приёмник [PowerGate] живёт в каждом процессе с VehicleGateway (основной и `:cluster`),
     * и SCREEN_ON приходит в оба почти одновременно. Второй ensure в этом окне после первого —
     * повтор того же события. Окно меньше [DELAY_MS]: разные события ближе этого и так
     * схлопывает `busy` внутри процесса, а следующее SCREEN_ON страховку получит.
     */
    const val DEDUP_MS = 5_000L

    /** Межпроцессный замок + elapsedRealtime последнего ensure (filesDir общий у процессов). */
    private const val LOCK_FILE = "camrest.lock"

    private val busy = AtomicBoolean(false)

    /** Пора ли выполнять ensure: прошлого не было, он был в прошлой загрузке или давно. */
    internal fun due(lastAtMs: Long?, nowMs: Long): Boolean =
        lastAtMs == null || lastAtMs <= 0L || nowMs - lastAtMs !in 0 until DEDUP_MS

    fun enabled(ctx: Context): Boolean =
        runCatching {
            ctx.getSharedPreferences("features", Context.MODE_PRIVATE)
                .getBoolean("f_${FeatureCatalog.ACC_CAMREST}", false)
        }.getOrDefault(false)

    fun onScreenOn(ctx: Context, log: (String) -> Unit = {}) {
        val app = ctx.applicationContext
        if (!enabled(app)) return
        if (!busy.compareAndSet(false, true)) return
        thread(name = "camrest-ensure", isDaemon = true) {
            try {
                Thread.sleep(DELAY_MS)
                val out = onceAcrossProcesses(app) {
                    runCatching { Applier.applyScript(app, SCRIPT, ENSURE) }
                        .getOrElse { "ERR ${it.message}" }
                } ?: return@thread // это SCREEN_ON уже обработал другой процесс
                log("camrest ensure: ${out.lines().lastOrNull { it.isNotBlank() } ?: "?"}")
            } catch (_: Throwable) {
            } finally {
                busy.set(false)
            }
        }
    }

    /**
     * Выполнить [block] одним процессом на событие: файловый замок на время вызова и отметка
     * времени в том же файле. null — другой процесс выполняет или только что выполнил.
     * Замок недоступен (ошибка ФС) — выполняем: лишний ensure лучше пропущенной страховки.
     */
    private fun <T> onceAcrossProcesses(app: Context, block: () -> T): T? {
        val raf = runCatching { RandomAccessFile(File(app.filesDir, LOCK_FILE), "rw") }.getOrNull()
            ?: return block()
        return raf.use { f ->
            val lock = try {
                f.channel.tryLock() ?: return null
            } catch (_: Exception) {
                return block()
            }
            try {
                val last = runCatching { if (f.length() >= 8) f.readLong() else null }.getOrNull()
                if (due(last, SystemClock.elapsedRealtime())) {
                    block().also {
                        runCatching {
                            f.seek(0)
                            f.writeLong(SystemClock.elapsedRealtime())
                        }
                    }
                } else {
                    null
                }
            } finally {
                runCatching { lock.release() }
            }
        }
    }
}
