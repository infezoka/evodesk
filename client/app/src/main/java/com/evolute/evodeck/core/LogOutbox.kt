package com.evolute.evodeck.core

import java.io.File
import java.util.Properties

/** Отправка набора файлов частями: подтверждённое второй раз не уходит. Без Android — JVM-тесты. */
internal object LogDelivery {
    /**
     * Больше — следующим запросом. Прокси сервера (Traefik с 2.11.2) по умолчанию даёт на приём всего запроса
     * 60 с: десятки мегабайт одним куском с мобильной сети не успеть никогда.
     */
    const val BATCH_BYTES = 8_000_000L

    class Result(val sent: List<File>, val rejected: List<File>, val left: List<File>, val error: UploadException?)

    fun batches(files: List<File>, max: Long = BATCH_BYTES): List<List<File>> {
        val out = ArrayList<List<File>>()
        var cur = ArrayList<File>()
        var size = 0L
        for (f in files) {
            if (cur.isNotEmpty() && size + f.length() > max) {
                out += cur
                cur = ArrayList()
                size = 0L
            }
            cur += f
            size += f.length()
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** [onSent] — сразу после подтверждения части. Останавливается на первой ошибке сервера или сети. */
    fun deliver(files: List<File>, onSent: (List<File>) -> Unit = {}, send: (List<File>) -> Unit): Result {
        val queue = ArrayDeque(batches(files))
        val sent = ArrayList<File>()
        val rejected = ArrayList<File>()
        var why: UploadException? = null
        while (queue.isNotEmpty()) {
            val b = queue.removeFirst()
            try {
                send(b)
                sent += b
                onSent(b)
            } catch (e: UploadException) {
                val drop = e.fault == UploadFault.REJECTED || e.fault == UploadFault.LOCAL
                when {
                    // Велик или испорчен один файл — остальные из-за него не теряем.
                    drop && b.size > 1 && (e.code == 413 || e.fault == UploadFault.LOCAL) ->
                        b.asReversed().forEach { queue.addFirst(listOf(it)) }
                    drop -> { rejected += b; why = e }
                    else -> return Result(sent, rejected, b + queue.flatten(), e)
                }
            }
        }
        return Result(sent, rejected, emptyList(), why)
    }

    /**
     * Быстрые повторы, пока человек ждёт: только когда сервер точно ничего не сохранил. Обрыв и ответы прокси
     * 502/504 сюда не входят — данные могли дойти, повтор сразу дал бы дубль.
     */
    fun <T> withRetry(pausesMs: LongArray = longArrayOf(3_000L, 10_000L), sleep: (Long) -> Unit = Thread::sleep, block: () -> T): T {
        for (pause in pausesMs) {
            try {
                return block()
            } catch (e: UploadException) {
                val safe = e.fault == UploadFault.NO_CONNECT ||
                    e.fault == UploadFault.SERVER && e.code != 502 && e.code != 504 && e.retryAfterMs <= pause
                if (!safe) throw e
                sleep(pause)
            }
        }
        return block()
    }
}

/**
 * Пакеты логов, которые сервер не принял: лежат в `files/log-outbox` и уходят сами. Файлы уже обезличены
 * ([DiagBundle]). Каталог пакета = файлы + `meta` (пишется последней: без неё пакет недописан и удаляется).
 * Без Android — JVM-тесты.
 */
internal class LogOutbox(
    private val dir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = Journal::line
) {
    class Meta(val device: String, val kind: String, val note: String?, val createdAt: Long, val fails: Int, val nextAt: Long)

    /**
     * Сколько файлов сохранено; 0 — ничего. Больше одной части (APK прошивки) не берём: каждый повтор стоил бы
     * десятков мегабайт мобильной сети. Не хватает места — без самых крупных.
     */
    fun put(files: List<File>, device: String, kind: String, note: String?, error: UploadException?): Int {
        val keep = files.filter { it.isFile && it.length() <= LogDelivery.BATCH_BYTES }.sortedBy { it.length() }.toMutableList()
        while (keep.sumOf { it.length() } > MAX_BYTES) keep.removeAt(keep.size - 1)
        if (keep.isEmpty()) return 0
        val t = now()
        val pkg = File(dir, "pkg-$t-${UploadHttp.uploadId(device, keep).take(8)}")
        return try {
            evict(keep.sumOf { it.length() })
            if (!pkg.mkdirs()) return 0
            // Порядок прежний: важное (журналы) — первым.
            for (f in files.filter(keep::contains)) {
                val dst = File(pkg, f.name)
                if (!f.renameTo(dst)) {
                    val at = f.lastModified()
                    f.copyTo(dst, overwrite = true)
                    dst.setLastModified(at)
                }
            }
            writeMeta(pkg, Meta(device, kind, note, t, 1, t + UploadBackoff.pauseMs(1, error)))
            keep.size
        } catch (e: Exception) {
            pkg.deleteRecursively()
            log("logs: пакет не сохранён — ${e.message ?: e.javaClass.simpleName}")
            0
        }
    }

    fun isEmpty(): Boolean = packages().isEmpty()

    /** Отправить созревшие пакеты, старые первыми; после ошибки сервера остальные ждут. Возвращает число ушедших. */
    fun flush(force: Boolean = false, send: (Meta, List<File>) -> Unit): Int {
        var gone = 0
        for (pkg in packages()) {
            val m = readMeta(pkg)
            if (m == null) {
                // Недописан: процесс закрыли на середине. Свежий может писаться прямо сейчас.
                if (now() - pkg.lastModified() !in 0..STALE_MS) pkg.deleteRecursively()
                continue
            }
            if (m.fails > MAX_TRIES || now() - m.createdAt > MAX_AGE_MS) {
                log("logs: пакет не отправлен за ${m.fails} попыток — удалён")
                pkg.deleteRecursively()
                continue
            }
            if (!force && !UploadBackoff.due(m.nextAt, now())) continue
            val r = LogDelivery.deliver(payload(pkg), onSent = { part -> part.forEach { it.delete() } }) { send(m, it) }
            r.rejected.forEach { it.delete() }
            if (r.rejected.isNotEmpty()) log("logs: сервер не принял ${r.rejected.joinToString { it.name }}: ${r.error?.message}")
            if (r.left.isEmpty()) {
                pkg.deleteRecursively()
                if (r.sent.isNotEmpty()) {
                    gone++
                    log("logs: отложенный пакет отправлен (${m.device}), файлов ${r.sent.size}")
                }
                continue
            }
            val pause = UploadBackoff.pauseMs(m.fails + 1, r.error)
            runCatching { writeMeta(pkg, Meta(m.device, m.kind, m.note, m.createdAt, m.fails + 1, now() + pause)) }
                .onFailure { log("logs: срок повтора не записан — ${it.message}") }
            log("logs: отложенный пакет не ушёл — ${r.error?.message?.take(160)}; повтор через ${pause / 60_000} мин")
            break
        }
        return gone
    }

    private fun packages(): List<File> =
        dir.listFiles { f -> f.isDirectory && f.name.startsWith("pkg-") }?.sortedBy { it.name } ?: emptyList()

    private fun payload(pkg: File): List<File> =
        pkg.listFiles { f -> f.isFile && f.name != META && f.name != "$META.tmp" }?.sortedBy { it.length() } ?: emptyList()

    /** Место под новый пакет: старые уступают. */
    private fun evict(incoming: Long) {
        val all = packages().toMutableList()
        while (all.isNotEmpty() && (all.size >= MAX_PACKAGES || all.sumOf(::size) + incoming > MAX_BYTES)) {
            log("logs: старый неотправленный пакет удалён — нет места под новый")
            all.removeAt(0).deleteRecursively()
        }
    }

    private fun size(pkg: File) = payload(pkg).sumOf { it.length() }

    private fun writeMeta(pkg: File, m: Meta) {
        val p = Properties()
        p["device"] = m.device
        p["kind"] = m.kind
        p["note"] = m.note.orEmpty()
        p["createdAt"] = m.createdAt.toString()
        p["fails"] = m.fails.toString()
        p["nextAt"] = m.nextAt.toString()
        val tmp = File(pkg, "$META.tmp")
        tmp.outputStream().use { p.store(it, null) }
        val meta = File(pkg, META)
        if (!tmp.renameTo(meta)) {
            // Windows не переименовывает поверх существующего файла (на Android/Unix renameTo заменяет атомарно).
            meta.delete()
            if (!tmp.renameTo(meta)) throw java.io.IOException("meta не записана")
        }
    }

    private fun readMeta(pkg: File): Meta? = runCatching {
        val p = Properties().apply { File(pkg, META).inputStream().use(::load) }
        Meta(
            p.getProperty("device"), p.getProperty("kind"), p.getProperty("note").ifBlank { null },
            p.getProperty("createdAt").toLong(), p.getProperty("fails").toInt(), p.getProperty("nextAt").toLong()
        )
    }.getOrNull()

    companion object {
        const val DIR = "log-outbox"
        private const val META = "meta"
        const val MAX_PACKAGES = 3
        const val MAX_BYTES = 32_000_000L
        const val MAX_TRIES = 12
        const val MAX_AGE_MS = 14 * 24 * 3600_000L
        private const val STALE_MS = 3600_000L
    }
}
