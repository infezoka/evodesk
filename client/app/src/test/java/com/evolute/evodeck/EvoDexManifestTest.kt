package com.evolute.evodeck

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * `evo.dex` в ассетах собран из текущих `native/src` (манифест `native/evo.dex.src.sha256`,
 * алгоритм — `native/dex-manifest.ps1`). Красный тест — запустить `native/build-native.ps1`.
 */
class EvoDexManifestTest {

    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "native/src").isDirectory }

    private fun sha(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test
    fun dexIsBuiltFromCurrentSources() {
        val text = File(root, "native/src").listFiles().orEmpty().filter { it.extension == "java" }.sortedBy { it.name }
            .joinToString("") { it.name + "\n" + it.readText().removePrefix("\uFEFF").replace("\r\n", "\n") }
        val m = File(root, "native/evo.dex.src.sha256").readLines().filter { '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        assertEquals("native/src изменён без пересборки evo.dex", m["src"], sha(text.toByteArray()))
        assertEquals(m["dex"], sha(File(root, "client/app/src/main/assets/evodeck/evo.dex").readBytes()))
    }
}
