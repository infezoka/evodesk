package com.evolute.fogbrake

import android.content.Context
import dadb.AdbKeyPair
import dadb.AdbShellStream
import dadb.Dadb
import java.io.Closeable
import java.io.File

data class ShellResult(val exitCode: Int, val output: String)

class Adb(private val ctx: Context, private val socketTimeout: Int = 120_000) : Closeable {

    private var dadb: Dadb? = null

    fun connect() {
        close()
        val dir = File(ctx.filesDir, "adb-keys").apply { mkdirs() }
        val priv = File(dir, "adbkey")
        val pub = File(dir, "adbkey.pub")
        if (!priv.exists()) AdbKeyPair.generate(priv, pub)
        val key = AdbKeyPair.read(priv, pub)
        dadb = Dadb.create(HOST, PORT, key, 8_000, socketTimeout)
    }

    fun shell(cmd: String): ShellResult {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        val r = d.shell(cmd)
        return ShellResult(r.exitCode, r.allOutput)
    }

    /** Интерактивная оболочка: stdin/stdout остаются открытыми (EvoCar serve). */
    fun openShell(cmd: String): AdbShellStream {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        return d.openShell(cmd)
    }

    fun push(file: File, remote: String, mode: Int): Boolean = try {
        val d = dadb ?: throw IllegalStateException("ADB не подключён")
        d.push(file, remote, mode, file.lastModified())
        true
    } catch (_: Throwable) {
        false
    }

    fun alive(): Boolean = try {
        shell("echo ok").output.trim() == "ok"
    } catch (_: Throwable) {
        false
    }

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
