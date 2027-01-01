package com.evolute.evodeck.ui.cluster

import java.io.File

/**
 * Файловое состояние безопасности слоя приборки без Android — для [ClusterSafety] и JVM-тестов.
 *
 * Файлы в [dir] общие для процессов (основной, `:cluster`, `:guard`), поэтому значения не
 * кэшируются. Часы, идентификатор загрузки и метка установленного APK приходят снаружи.
 *
 * Блокировка (`cluster.enabled=0`) ставится после [MAX_CRASHES] падений подряд или
 * [MAX_QUICK_REBOOTS] перезагрузок ГУ подряд в первые минуты показа слоя. Снимает её
 * только [enableManually]: ни отказ [begin], ни [endClean] её не трогают.
 */
class ClusterSafetyState(
    private val dir: File,
    private val uptime: () -> Long,
    private val bootId: () -> String,
    /** versionCode + lastUpdateTime; пусто — неизвестно. */
    private val appStamp: () -> String
) {
    private fun file(name: String) = File(dir, name)

    fun write(name: String, text: String) {
        val f = file(name)
        // Пишут три процесса (основной, :cluster, :guard): общий `name.tmp` давал гонку —
        // один процесс переименовывал недописанный файл другого. createTempFile даёт
        // уникальное имя в том же каталоге (rename остаётся атомарным).
        var tmp: File? = null
        runCatching {
            val t = File.createTempFile("$name.", ".tmp", dir)
            tmp = t
            t.writeText(text)
            // rename(2) заменяет файл атомарно; на Windows/JVM renameTo не перезаписывает
            // существующий файл, поэтому идём через NIO с REPLACE_EXISTING.
            val src = t.toPath()
            val dst = f.toPath()
            try {
                java.nio.file.Files.move(
                    src, dst,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Throwable) {
                java.nio.file.Files.move(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }.onFailure {
            // Неудачная запись не оставляет мусорных tmp в filesDir.
            runCatching { tmp?.delete() }
        }
    }

    fun read(name: String): String = runCatching { file(name).readText().trim() }.getOrDefault("")

    val crashes: Int get() = read(CRASHES).toIntOrNull() ?: 0

    /** Перезагрузки подряд, случившиеся до [markStable]. */
    val quickReboots: Int get() = read(REBOOTS).toIntOrNull() ?: 0

    fun isEnabled(): Boolean = read(ENABLED) == "1"

    /** Сессия слоя открыта (begin() прошёл, но закрытия ещё не было). */
    fun isSessionOpen(): Boolean = read(STATE) == RUNNING

    /** Нет файла — блокировки нет: слой ещё ни разу не падал. */
    fun isBlocked(): Boolean =
        read(ENABLED) == "0" || crashes >= MAX_CRASHES || quickReboots >= MAX_QUICK_REBOOTS

    fun begin(): Boolean {
        var c = crashes
        var r = quickReboots
        val curBoot = bootId()
        val curApp = appStamp()
        // Нет метки при живом состоянии — его оставила версия, которая метку ещё не писала.
        val updated = curApp.isNotEmpty() && read(APP) != curApp
        // Падения прошлой версии (сторож мог засчитать саму установку APK) новой не вменяем.
        if (updated && c < MAX_CRASHES) c = 0
        if (read(STATE) == RUNNING) {
            val started = read(STARTED).toLongOrNull() ?: 0L
            if (ClusterSafety.rebootedBetween(read(BOOT), curBoot, started, uptime())) {
                // "0" пишет только begin(); у старых версий файла нет — ребут не считаем.
                if (read(STABLE) == "0") r++
            } else if (!updated) {
                c++
            }
        }
        write(CRASHES, c.toString())
        write(REBOOTS, r.toString())
        if (curBoot.isNotEmpty()) write(BOOT, curBoot)
        if (curApp.isNotEmpty()) write(APP, curApp)
        if (isBlocked()) {
            write(ENABLED, "0")
            // Сессии нет: повторный отказ не должен выглядеть ещё одним падением.
            write(STATE, CLOSED)
            return false
        }
        write(STABLE, "0")
        write(STATE, RUNNING)
        write(STARTED, uptime().toString())
        return true
    }

    /** Слой проработал [STABLE_MS] — серия «ребут сразу после показа» прервана. */
    fun markStable() {
        write(STABLE, "1")
        write(REBOOTS, "0")
    }

    fun enableManually() {
        write(CRASHES, "0")
        write(REBOOTS, "0")
        write(STATE, CLOSED)
        write(ENABLED, "1")
    }

    /**
     * Штатное закрытие. [began] = false — [begin] отказал или не вызывался: такая «сессия»
     * не может обнулять счётчик, иначе блокировка держалась бы ровно один запуск.
     */
    fun endClean(began: Boolean = true) {
        if (!began) return
        write(STATE, CLOSED)
        write(CRASHES, "0")
        write(BEAT, "-1")
    }

    /** Завершает аварийную сессию, сохраняя счётчик падений. */
    fun endCrash() {
        write(STATE, CLOSED)
        write(BEAT, "-1")
    }

    fun noteCrash() {
        val c = crashes + 1
        write(CRASHES, c.toString())
        if (c >= MAX_CRASHES) write(ENABLED, "0")
    }

    companion object {
        const val MAX_CRASHES = 2
        const val MAX_QUICK_REBOOTS = 2

        /** Сколько слой должен проработать, чтобы следующий ребут не считался его виной. */
        const val STABLE_MS = 3 * 60_000L

        const val BEAT = "cluster.beat"
        const val TARGET = "cluster.target"
        private const val STATE = "cluster.state"
        private const val CRASHES = "cluster.crashes"
        private const val ENABLED = "cluster.enabled"
        private const val STARTED = "cluster.started"
        private const val BOOT = "cluster.boot"
        private const val REBOOTS = "cluster.reboots"
        private const val STABLE = "cluster.stable"
        private const val APP = "cluster.app"
        private const val RUNNING = "RUNNING"
        private const val CLOSED = "CLOSED"
    }
}
