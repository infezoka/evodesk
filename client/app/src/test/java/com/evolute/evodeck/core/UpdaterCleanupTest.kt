package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** Остатки самообновления `update-<vc>.apk` старше/равной установленной версии чистятся. */
class UpdaterCleanupTest {

    @Test
    fun removesOnlyOldUpdateApks() {
        val dir = Files.createTempDirectory("evodeck-upd").toFile()
        try {
            val old = dir.resolve("update-49.apk").apply { writeText("old") }
            val cur = dir.resolve("update-50.apk").apply { writeText("cur") }
            val new = dir.resolve("update-51.apk").apply { writeText("new") }
            val other = dir.resolve("keep.apk").apply { writeText("keep") }
            assertEquals(2, Updater.cleanupOld(dir, currentVersionCode = 50))
            assertFalse(old.exists())
            assertFalse(cur.exists())
            assertTrue(new.exists())
            assertTrue(other.exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
