package com.evolute.evodeck.core

import android.content.Context
import com.evolute.evodeck.BuildConfig
import java.io.File
import java.security.MessageDigest

/**
 * Обновление root-моста `EvoCar` на устройстве.
 *
 * Раньше dex копировался только если файла не было, поэтому после обновления
 * приложения на устройстве оставался старый EvoCar без новых команд. Теперь
 * рядом с dex лежит маркер версии: при изменении ассета или versionCode файл
 * перезаписывается.
 */
object EvoDex {
    const val DIR = "/data/local/tmp/evodeck"
    const val DEX = "$DIR/evo.dex"
    private const val MARKER = "$DIR/evo.dex.version"

    fun ensure(ctx: Context, adb: Adb): Boolean = runCatching {
        val local = File(ctx.cacheDir, "evo.dex")
        ctx.assets.open("evodeck/evo.dex").use { input ->
            local.outputStream().use { output -> input.copyTo(output) }
        }
        val marker = "${sha256(local)}-${BuildConfig.VERSION_CODE}"
        adb.shell("mkdir -p $DIR")
        val current = adb.shell("cat $MARKER 2>/dev/null").output.trim()
        if (current == marker) return@runCatching true
        if (!adb.push(local, DEX, 0b110100100)) return@runCatching false
        adb.shell("chmod 644 $DEX")
        adb.shell("echo '$marker' > $MARKER")
        true
    }.getOrDefault(false)

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
