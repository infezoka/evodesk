package com.evolute.evodeck.core.fogbrake

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * Межпроцессное хранилище FogBrake без Android (тестируется на JVM).
 *
 * Почему не SharedPreferences: у UI и `:cluster` раздельные кэши prefs, и
 * `apply()` одного процесса сбрасывал на диск всю его устаревшую копию —
 * запись `lastCommand*` из `:cluster` возвращала `master=true`/EULA,
 * которые пользователь уже выключил в UI.
 *
 * Здесь:
 * - [settingsFile] — пользовательские настройки и EULA, меняет только UI;
 * - [stateFile] — служебное `lastCommandOn/At`, пишет автоматика;
 * - каждое чтение идёт с диска (кэша нет), каждая запись — read-modify-write
 *   под файловой блокировкой, через tmp + fsync + атомарный rename.
 */
class FogBrakeFiles(private val dir: File) {

    val settingsFile = File(dir, SETTINGS_FILE)
    val stateFile = File(dir, STATE_FILE)
    private val lockFile = File(dir, LOCK_FILE)

    fun hasSettings(): Boolean = settingsFile.exists()

    fun settings(): FogBrakeSettings =
        FogBrakeSettings.decode(read(settingsFile).getProperty(KEY_SETTINGS))

    fun setSettings(s: FogBrakeSettings) =
        update(settingsFile) { it.setProperty(KEY_SETTINGS, FogBrakeSettings.encode(s)) }

    fun eulaAccepted(): Boolean = read(settingsFile).getProperty(KEY_EULA) == "true"

    fun setEulaAccepted(v: Boolean) =
        update(settingsFile) { it.setProperty(KEY_EULA, v.toString()) }

    fun lastCommandOn(): Boolean = read(stateFile).getProperty(KEY_LAST_ON) == "true"

    fun lastCommandAt(): Long = read(stateFile).getProperty(KEY_LAST_AT)?.toLongOrNull() ?: 0L

    fun setLastCommand(on: Boolean? = null, at: Long? = null) = update(stateFile) { p ->
        on?.let { p.setProperty(KEY_LAST_ON, it.toString()) }
        at?.let { p.setProperty(KEY_LAST_AT, it.toString()) }
    }

    /**
     * Однократный перенос из старых SharedPreferences: только если файла
     * настроек ещё нет (проверка под блокировкой — два процесса не перетрут друг друга).
     */
    fun migrateIfMissing(settingsRaw: String?, eula: Boolean, lastOn: Boolean, lastAt: Long): Boolean =
        locked {
            if (settingsFile.exists()) return@locked false
            val p = Properties()
            if (settingsRaw != null) p.setProperty(KEY_SETTINGS, settingsRaw)
            p.setProperty(KEY_EULA, eula.toString())
            writeAtomic(settingsFile, p)
            if (!stateFile.exists()) {
                val st = Properties()
                st.setProperty(KEY_LAST_ON, lastOn.toString())
                st.setProperty(KEY_LAST_AT, lastAt.toString())
                writeAtomic(stateFile, st)
            }
            true
        }

    private fun update(f: File, block: (Properties) -> Unit) = locked {
        val p = read(f)
        block(p)
        // Служебное состояние пишется heartbeat'ом раз в секунду — без fsync,
        // чтобы не изнашивать накопитель; переименование всё равно атомарно.
        writeAtomic(f, p, sync = f != stateFile)
    }

    private fun <T> locked(block: () -> T): T = synchronized(JVM_LOCK) {
        dir.mkdirs()
        RandomAccessFile(lockFile, "rw").use { raf ->
            val lock = raf.channel.lock()
            try {
                block()
            } finally {
                runCatching { lock.release() }
            }
        }
    }

    companion object {
        const val SETTINGS_FILE = "fogbrake_settings.properties"
        const val STATE_FILE = "fogbrake_state.properties"
        private const val LOCK_FILE = "fogbrake.lock"
        private const val KEY_SETTINGS = "settings"
        private const val KEY_EULA = "eula_accepted"
        private const val KEY_LAST_ON = "last_command_on"
        private const val KEY_LAST_AT = "last_command_at"

        /** FileLock внутри одной JVM не реентерабелен между каналами — сериализуем потоки. */
        private val JVM_LOCK = Any()

        internal fun read(f: File): Properties {
            val p = Properties()
            if (!f.exists()) return p
            runCatching { f.inputStream().use { p.load(it) } }
            return p
        }

        internal fun writeAtomic(f: File, p: Properties, sync: Boolean = true) {
            val tmp = File(f.parentFile, f.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                p.store(out, null)
                out.flush()
                if (sync) runCatching { out.fd.sync() }
            }
            try {
                Files.move(tmp.toPath(), f.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
