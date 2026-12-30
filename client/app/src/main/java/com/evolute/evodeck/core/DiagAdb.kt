package com.evolute.evodeck.core

import android.content.Context
import dadb.AdbShellStream
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ADB для сбора логов: каждой команде — своё соединение с 127.0.0.1:5555, а пропавший adbd ждём и открываем соединение заново.
 *
 * Почему не общий [AdbShell] (разбор пакета 27.12.2026 10:56, `device-keys`: «err null», дальше всё пропущено):
 * - `Dadb` переподключается, только если сокет закрыли мы сами. Закрыл adbd — каждая следующая команда того же сеанса обрывается;
 * - любую ошибку чтения, и срок сокета тоже, dadb отдаёт как `EOFException` без текста. Сокет ждал 8 с тишины при сроке команды
 *   12 с, поэтому долгое молчание выглядело обрывом. Здесь срок один — срок команды, и назван он сроком;
 * - кэш [AdbShell] делят корутины дашборда: чужая неудачная проверка закрывает сеанс посреди нашей команды.
 *
 * Только подключается: `adb_enabled`, порт, `root:` и DoIP не трогает. Не вернулся adbd сам — честно говорим об этом.
 */
class DiagAdb internal constructor(
    private val limits: Limits = Limits(),
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val link: (Int) -> Link
) {
    constructor(ctx: Context) : this(link = { ms -> AdbLink(Adb(ctx.applicationContext, socketTimeout = ms, connectTimeout = CONNECT_MS)) })

    /** Одно соединение на одну команду. */
    internal interface Link : Closeable {
        /** Соединиться, ничего не запуская: до этого места команду можно повторять без оглядки. */
        fun handshake()
        fun open(cmd: String): AdbShellStream
    }

    private class AdbLink(private val adb: Adb) : Link {
        override fun handshake() {
            adb.connect()
            adb.handshake()
        }
        override fun open(cmd: String) = adb.openShell(cmd)
        override fun close() = adb.close()
    }

    /** [firstMs] — ждать, если ADB не отвечал ни разу; [outageMs] — после обрыва; [totalMs] и [reopens] — на весь сбор. */
    internal data class Limits(
        val firstMs: Long = 5_000L, val outageMs: Long = 12_000L, val totalMs: Long = 30_000L, val reopens: Int = 5,
        val probeMs: Long = 4_000L, val stepMs: Long = 500L
    )

    private var ready = false
    private var seen = false
    private var uid = ""
    private var broke = ""
    private var waited = 0L
    private var reopened = 0

    /** Почему дальше не пробуем; null — ещё пробуем. */
    var lost: String? = null
        private set

    /**
     * Выполнить [cmd] один раз. Срок [ms] идёт с момента, когда соединение есть. Команда, до которой обрыв не дал дойти, запускается
     * после переоткрытия; начатая не повторяется — решает вызывающий по [DeviceDiag.Answer.broken].
     */
    @Synchronized
    fun ask(cmd: String, ms: Long): DeviceDiag.Answer {
        var note = ""
        repeat(2) {
            if (!ready) note = listOf(note, reopen() ?: return gone(note)).filter { it.isNotEmpty() }.joinToString("; ")
            val a = run(cmd, ms)
            ready = a != null && a.error == null
            if (a != null) {
                if (a.broken) broke = a.error.orEmpty()
                return if (note.isEmpty()) a else a.copy(reopened = note)
            }
        }
        // Дважды проверка прошла, а соединение для команды — нет.
        return DeviceDiag.Answer("", null, "нет связи: $broke", 0, broken = true, reopened = note.ifEmpty { null })
    }

    /** [ask] и одна вторая попытка, если сеанс оборвался, не дав ни строки. Только для команд, которые лишь читают. */
    fun sure(cmd: String, ms: Long): DeviceDiag.Answer {
        val a = ask(cmd, ms)
        return if (a.broken && a.text.isBlank() && lost == null) ask(cmd, ms) else a
    }

    private fun gone(note: String) =
        DeviceDiag.Answer("", null, "нет связи: $lost", 0, broken = true, reopened = note.ifEmpty { null })

    /** Дождаться adbd. Пустая строка — он и не пропадал; null — не дождались, причина в [lost]. */
    private fun reopen(): String? {
        if (lost != null) return null
        val was = broke
        if (was.isNotEmpty() && seen && ++reopened > limits.reopens) {
            lost = "ADB оборвался ${limits.reopens + 1} раз, больше не открываю ($was)"
            return null
        }
        val limit = if (seen) minOf(limits.outageMs, limits.totalMs - waited) else limits.firstMs
        val t0 = System.nanoTime()
        fun spent() = (System.nanoTime() - t0) / 1_000_000L
        var tries = 0
        while (true) {
            val a = run(PROBE, limits.probeMs)
            val ok = a != null && a.error == null && a.text.trim().startsWith(DeviceDiag.ALIVE)
            if (ok) {
                val now = a!!.text.trim().removePrefix(DeviceDiag.ALIVE).trim()
                val root = if (uid == "0" && now != "0") "; adbd вернулся без root (uid $now) — часть данных не прочитается" else ""
                val quiet = was.isEmpty() && tries == 0
                if (seen) waited += spent()
                val note = when {
                    quiet && root.isEmpty() -> ""
                    !seen -> "ADB ответил через ${DeviceDiag.sec(spent())}"
                    else -> "соединение открыто заново через ${DeviceDiag.sec(spent())}$root"
                }
                uid = now
                seen = true
                broke = ""
                ready = true
                return note
            }
            tries++
            if (a != null) broke = a.error ?: "ответ «${a.text.trim().take(40)}»"
            if (spent() + limits.stepMs >= limit) break
            pause(limits.stepMs)
        }
        if (seen) waited += spent()
        lost = "${Adb.HOST}:${Adb.PORT} не ответил за ${DeviceDiag.sec(spent())}, попыток $tries ($broke)"
        return null
    }

    /** null — соединиться не вышло, команда не запускалась (причина в [broke]). */
    private fun run(cmd: String, ms: Long): DeviceDiag.Answer? {
        val l = try {
            link(ms.toInt())
        } catch (t: Throwable) {
            broke = DeviceDiag.why(t)
            return null
        }
        try {
            l.handshake()
        } catch (t: Throwable) {
            broke = DeviceDiag.why(t)
            runCatching { l.close() }
            return null
        }
        val cut = AtomicBoolean(false)
        val t0 = System.nanoTime()
        // Чтение само по себе не прервать: в срок закрываем сокет из другого потока.
        val guard = WATCH.schedule({ cut.set(true); runCatching { l.close() } }, ms, TimeUnit.MILLISECONDS)
        val a = try {
            val s = l.open(cmd)
            // Поток отдельно не закрываем: на мёртвом сокете close бросает и терял бы прочитанное. Закроет соединение.
            DeviceDiag.read(Deadline.after(ms)) { s.read() }
        } catch (t: Throwable) {
            DeviceDiag.Answer("", null, DeviceDiag.why(t), (System.nanoTime() - t0) / 1_000_000L, broken = true)
        } finally {
            guard.cancel(false)
            runCatching { l.close() }
        }
        return if (cut.get() && a.error != null) a.copy(error = DeviceDiag.EXPIRED, broken = false) else a
    }

    private companion object {
        const val CONNECT_MS = 2_000
        /** Живой ли adbd и под кем: после перезапуска он может вернуться без root. */
        const val PROBE = "${DeviceDiag.ALIVE_CMD}; id -u"

        val WATCH = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "diag-adb-deadline").apply { isDaemon = true } }
    }
}
