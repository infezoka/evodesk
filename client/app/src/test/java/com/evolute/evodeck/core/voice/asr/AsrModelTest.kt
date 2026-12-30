package com.evolute.evodeck.core.voice.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class AsrModelTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun zip(vararg names: String): File = tmp.newFile().also { f ->
        ZipOutputStream(f.outputStream()).use { z -> for (n in names) { z.putNextEntry(ZipEntry(n)); z.write(byteArrayOf(1)); z.closeEntry() } }
    }

    private val good = listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst", "graph/Gr.fst", "ivector/final.ie").map { "${AsrModel.NAME}/$it" }.toTypedArray()

    @Test
    fun unpacksOnlyWholeModel() {
        val root = tmp.newFolder()
        val dir = File(root, AsrModel.NAME)
        assertFalse(AsrModel.ready(dir))
        assertTrue(runCatching { AsrModel.unpack(zip(*good.drop(1).toTypedArray()), root) }.isFailure)
        assertFalse("обрывок не готов", AsrModel.ready(dir))
        AsrModel.unpack(zip(*good), root)
        assertTrue(AsrModel.ready(dir))
        assertEquals("временного не осталось", listOf(AsrModel.NAME), root.list()!!.toList())
    }

    @Test
    fun zipCannotEscape() {
        val root = tmp.newFolder()
        assertTrue(runCatching { AsrModel.extract(zip("../evil"), File(root, "in").apply { mkdirs() }) }.isFailure)
        assertFalse(File(root, "evil").exists())
    }

    @Test
    fun sourceIsPinned() {
        assertTrue(AsrModel.URL_ZIP.startsWith("https://alphacephei.com/") && AsrModel.URL_ZIP.endsWith("vosk-model-small-ru-0.22.zip"))
        assertTrue(AsrModel.SHA256.matches(Regex("[0-9a-f]{64}")))
    }
}
