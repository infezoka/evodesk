package com.evolute.evodeck.core.trip

import com.evolute.evodeck.core.UploadBackoff
import com.evolute.evodeck.core.UploadException
import com.evolute.evodeck.core.UploadFault
import java.io.File
import java.util.Properties

/**
 * Проход очереди поездок: что отправить, когда повторить и что больше не слать. Без Android — JVM-тесты.
 *
 * Пауза после ошибки ([STATE]) лежит на диске и общая для всей очереди: при лежащем сервере повтор каждые
 * 2 мин заново отправлял бы целый CSV (10 МБ × 30 раз в час). Отказ по самому файлу (413 и т.п.) очередь не
 * держит: файл помечается ([TripUploadPlan.REJECT_SUFFIX]), следующие идут дальше.
 */
class TripUploadQueue(
    private val dir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit
) {
    private class Pause(val target: String, val fails: Int, val until: Long)

    /** Диск полон — отметку записать нельзя: помним в процессе, иначе файл уходил бы снова и снова. */
    private val sentKeys = HashSet<String>()
    private var pauseInMemory: Pause? = null

    /**
     * @param target адрес и ключ доступа (их отпечаток): сменились — прежняя пауза не действует
     * @param manual кнопка «Отправить сейчас»: без пауз, вместе с отклонёнными и только что закрытой поездкой
     * @return сколько отправлено
     */
    fun flush(url: String, target: String, active: File?, maxFiles: Int, manual: Boolean, send: (List<File>) -> String): Int {
        val before = readPause()?.takeIf { it.target == target }
        if (!manual && before != null && !UploadBackoff.due(before.until, now())) return 0
        var fails = before?.fails ?: 0
        var sent = 0
        var tries = 0
        for (csv in TripUploadPlan.pending(dir, url, active)) {
            if (tries >= maxFiles) break
            // Ключ снимаем ДО отправки: изменится файл — отметка не совпадёт, и он уйдёт ещё раз, а не потеряется.
            val key = TripUploadPlan.key(url, csv)
            if (key in sentKeys) continue
            if (!manual && (TripUploadPlan.isRejected(csv, key, now()) || TripUploadPlan.mayResume(dir, csv, now()))) continue
            tries++
            val files = listOf(csv, TripStore.sidecar(csv)).filter { it.isFile }
            try {
                val reply = send(files)
                TripStore.writeAtomic(TripUploadPlan.marker(csv), key)
                if (!TripUploadPlan.isUploaded(url, csv)) sentKeys += key
                runCatching { TripUploadPlan.rejectMark(csv).delete() }
                clearPause()
                fails = 0
                sent++
                log("trip log uploaded: ${csv.name} ${csv.length() / 1024} KB (${reply.take(60)})")
            } catch (e: Exception) {
                val u = e as? UploadException
                if (u?.fault == UploadFault.LOCAL) {
                    // В сеть не ходили: нечитаемый файл не должен занимать место следующего.
                    tries--
                    log("trip upload failed: ${csv.name}: ${u.message}")
                    continue
                }
                if (u?.fault == UploadFault.REJECTED) {
                    TripStore.writeAtomic(TripUploadPlan.rejectMark(csv), "${now()}\n$key")
                    log("trip upload: сервер не принимает ${csv.name} (${u.message}) — пропускаю, следующая попытка через неделю")
                    continue
                }
                fails++
                val pause = UploadBackoff.pauseMs(fails, u)
                writePause(Pause(target, fails, now() + pause))
                log("trip upload failed: ${csv.name}: ${e.message ?: e.javaClass.simpleName}; повтор через ${pause / 60_000} мин")
                break
            }
        }
        return sent
    }

    private fun readPause(): Pause? = pauseInMemory ?: runCatching {
        val p = Properties().apply { File(dir, STATE).inputStream().use(::load) }
        Pause(p.getProperty("target"), p.getProperty("fails").toInt(), p.getProperty("until").toLong())
    }.getOrNull()

    private fun writePause(p: Pause) {
        val text = "target=${p.target}\nfails=${p.fails}\nuntil=${p.until}\n"
        val f = File(dir, STATE)
        TripStore.writeAtomic(f, text)
        pauseInMemory = p.takeIf { runCatching { f.readText() }.getOrNull() != text }
    }

    private fun clearPause() {
        pauseInMemory = null
        runCatching { File(dir, STATE).delete() }
    }

    companion object {
        const val STATE = ".upload.state"
    }
}
