package com.evolute.evodeck.scenario

import java.io.File
import java.io.FileOutputStream

/**
 * Файловая часть [ScenarioRepository] без Android (JVM-тесты).
 *
 * - Разбор поэлементный ([RuleStore.decodeLenient]): одно битое правило не
 *   обнуляет набор; исходный файл с пропусками сохраняется как `.corrupt`,
 *   чтобы следующий save не стёр его бесследно.
 * - Корень не разбирается — пробуем резервную копию.
 * - [save] возвращает успех: tmp + fsync + rename, ошибки не глотаются молча.
 */
class RuleFiles(
    private val file: File,
    private val backup: File,
    /** Старый общий `scenarios.json` (только для профиля p1), читается, если [file] нет. */
    private val legacy: File? = null
) {
    /** Ошибки последнего [load] (пропущенные правила / порча файла); пусто — всё прочитано. */
    @Volatile
    var lastLoadErrors: List<String> = emptyList()
        private set

    fun load(): List<Rule> {
        val source = when {
            file.exists() -> file
            legacy != null && legacy.exists() -> legacy
            else -> {
                lastLoadErrors = emptyList()
                return emptyList()
            }
        }
        val primary = runCatching { RuleStore.decodeLenient(source.readText()) }
        primary.getOrNull()?.let { d ->
            lastLoadErrors = d.errors
            if (d.errors.isNotEmpty() && source == file) {
                runCatching { source.copyTo(corrupt(), overwrite = true) }
            }
            return d.rules
        }

        // Корень основного файла не разбирается: не затираем им резервную копию, а пробуем её.
        val fromBackup = runCatching { RuleStore.decodeLenient(backup.readText()) }.getOrNull()
        if (source == file) {
            runCatching { source.copyTo(corrupt(), overwrite = true) }
        }
        if (fromBackup != null && source == file) {
            // Восстанавливаем основной файл, иначе следующий save() перезапишет backup порчей.
            runCatching { backup.copyTo(file, overwrite = true) }
        }
        lastLoadErrors = listOf("файл правил повреждён: ${primary.exceptionOrNull()?.message}") +
            (fromBackup?.errors ?: listOf("резервная копия не читается"))
        return fromBackup?.rules ?: emptyList()
    }

    /** @return true — файл записан и заменён атомарно. */
    fun save(rules: List<Rule>): Boolean {
        val tmp = File(file.path + ".tmp")
        return runCatching {
            file.parentFile?.mkdirs()
            if (file.exists()) file.copyTo(backup, overwrite = true)
            FileOutputStream(tmp).use { out ->
                out.write(RuleStore.encode(rules).toByteArray(Charsets.UTF_8))
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(file)) {
                // Windows/JVM-тесты: rename поверх существующего файла не работает.
                if (!(file.delete() && tmp.renameTo(file))) error("rename ${tmp.name} → ${file.name}")
            }
            true
        }.getOrElse {
            runCatching { tmp.delete() }
            false
        }
    }

    fun delete() {
        runCatching { file.delete() }
        runCatching { backup.delete() }
    }

    private fun corrupt() = File(file.path + ".corrupt")
}
