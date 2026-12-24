package com.evolute.sleepfix.adb

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.Closeable
import java.io.File

data class ShellResult(val exitCode: Int, val output: String)

/** Одна команда на машине. Через интерфейс логика обслуживания проверяется на фейковом shell. */
fun interface Shell {
    fun run(cmd: String): ShellResult
}

/**
 * Локальная adb-сессия (127.0.0.1:5555).
 *
 * Копия `client/app/src/main/java/com/evolute/evodeck/core/Adb.kt` без `openShell` и `push`:
 * SleepFix не держит интерактивных потоков и ничего не раскладывает на машине. Отличия от
 * оригинала: реализует [Shell] и ждёт ответ не 120, а 20 секунд — длинных команд у SleepFix нет.
 *
 * `Dadb.create` не открывает соединение: оно появляется при первой команде. Поэтому
 * [connect] сам по себе ничего не доказывает — живость проверяет [ping].
 */
class Adb(
    private val ctx: Context,
    private val socketTimeout: Int = 20_000,
    private val connectTimeout: Int = 8_000
) : Closeable, Shell {

    private var dadb: Dadb? = null

    fun connect() {
        close()
        val dir = File(ctx.filesDir, "adb-keys").apply { mkdirs() }
        val priv = File(dir, "adbkey")
        val pub = File(dir, "adbkey.pub")
        if (!priv.exists()) AdbKeyPair.generate(priv, pub)
        val key = AdbKeyPair.read(priv, pub)
        dadb = Dadb.create(HOST, PORT, key, connectTimeout, socketTimeout)
    }

    /** Реальная проверка соединения: null — adbd ответил, иначе причина. */
    fun ping(): String? = try {
        val out = shell("echo ok").output.trim()
        if (out == "ok") null else "неожиданный ответ «${out.take(80)}»"
    } catch (t: Throwable) {
        t.message ?: t.javaClass.simpleName
    }

    fun shell(cmd: String): ShellResult {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        val r = d.shell(cmd)
        return ShellResult(r.exitCode, r.allOutput)
    }

    override fun run(cmd: String): ShellResult = shell(cmd)

    fun alive(): Boolean = ping() == null

    override fun close() {
        try {
            dadb?.close()
        } catch (_: Throwable) {
        }
        dadb = null
    }

    companion object {
        const val HOST = "127.0.0.1"
        const val PORT = 5555
    }
}
