package com.evolute.evodeck.core.fogbrake

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FogBrakeFilesTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("fogbrake").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun twoInstancesSeeEachOthersWritesAndEulaSurvives() {
        val a = FogBrakeFiles(dir) // «UI»
        val b = FogBrakeFiles(dir) // «:cluster»
        a.setEulaAccepted(true)
        a.setSettings(FogBrakeSettings(master = true, mode = FogMode.BLINK))
        assertTrue(b.settings().master)

        b.setSettings(b.settings().copy(master = false))
        assertFalse(a.settings().master)
        assertFalse(b.settings().master)
        assertEquals(FogMode.BLINK, a.settings().mode)
        assertTrue(a.eulaAccepted())
        assertTrue(b.eulaAccepted())
    }

    @Test
    fun lastCommandWritesDoNotTouchSettings() {
        val ui = FogBrakeFiles(dir)
        val cluster = FogBrakeFiles(dir)
        ui.setEulaAccepted(true)
        ui.setSettings(FogBrakeSettings(master = true))
        val cached = cluster.settings() // «устаревшая копия» в :cluster
        assertTrue(cached.master)

        ui.setSettings(FogBrakeSettings(master = false))
        ui.setEulaAccepted(false)
        cluster.setLastCommand(on = true, at = 123L)
        cluster.setLastCommand(at = 456L)

        assertFalse(ui.settings().master)
        assertFalse(ui.eulaAccepted())
        assertTrue(ui.lastCommandOn())
        assertEquals(456L, ui.lastCommandAt())
    }

    @Test
    fun migrationOnlyWhenFileMissing() {
        val f = FogBrakeFiles(dir)
        assertFalse(f.hasSettings())
        val raw = FogBrakeSettings.encode(FogBrakeSettings(master = true))
        assertTrue(f.migrateIfMissing(raw, eula = true, lastOn = true, lastAt = 7L))
        assertTrue(f.settings().master)
        assertTrue(f.eulaAccepted())
        assertEquals(7L, f.lastCommandAt())

        f.setSettings(FogBrakeSettings(master = false))
        // Повторная миграция (другой процесс со старыми prefs) не перетирает файл.
        assertFalse(f.migrateIfMissing(raw, eula = true, lastOn = false, lastAt = 0L))
        assertFalse(f.settings().master)
        assertEquals(7L, f.lastCommandAt())
    }

    @Test
    fun defaultsWhenNothingStored() {
        val f = FogBrakeFiles(dir)
        assertFalse(f.settings().master)
        assertFalse(f.eulaAccepted())
        assertFalse(f.lastCommandOn())
        assertEquals(0L, f.lastCommandAt())
    }

    @Test
    fun noTmpLeftAfterWrite() {
        val f = FogBrakeFiles(dir)
        f.setSettings(FogBrakeSettings(master = true))
        f.setLastCommand(on = false, at = 1L)
        assertFalse(File(dir, FogBrakeFiles.SETTINGS_FILE + ".tmp").exists())
        assertFalse(File(dir, FogBrakeFiles.STATE_FILE + ".tmp").exists())
    }
}
