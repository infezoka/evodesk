package com.evolute.evodeck.core.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Разбор `manifest.txt` бэкапа: поля, несколько APK, выбор base.
 * Проверка sha256 ([BackupManifest.verify]) работает через ADB и на JVM не тестируется.
 */
class BackupManifestTest {

    private val hashBase = "a".repeat(64)
    private val hashSplit = "0123456789abcdef".repeat(4)

    private val manifest = """
        package=com.example.app
        label=Example App
        version=4.21
        created=20261209-101500
        apk=base.apk sha256=$hashBase
        apk=split_config.arm64_v8a.apk sha256=$hashSplit
    """.trimIndent()

    @Test
    fun parseReadsFieldsAndAllApks() {
        val backup = BackupManifest.parse(manifest, "/storage/1A2B/evodeck-backup/com.example.app-1")
        assertNotNull(backup)
        backup!!
        assertEquals("com.example.app", backup.pkg)
        assertEquals("Example App", backup.label)
        assertEquals("4.21", backup.version)
        assertEquals("20261209-101500", backup.created)
        assertEquals("/storage/1A2B/evodeck-backup/com.example.app-1", backup.dir)
        assertEquals(listOf("base.apk", "split_config.arm64_v8a.apk"), backup.apks.map { it.name })
    }

    @Test
    fun parseKeepsHashesPerApk() {
        val backup = BackupManifest.parse(manifest)!!
        assertEquals(hashBase, backup.apks[0].sha256)
        assertEquals(hashSplit, backup.apks[1].sha256)
    }

    @Test
    fun parseLowercasesHash() {
        val upper = manifest.replace(hashBase, hashBase.uppercase())
        val backup = BackupManifest.parse(upper)!!
        assertEquals(hashBase, backup.apks[0].sha256)
    }

    @Test
    fun baseApkSkipsSplitsAndConfigs() {
        val backup = BackupManifest.parse(manifest)!!
        assertEquals("base.apk", backup.baseApk()?.name)
    }

    @Test
    fun baseApkIsNullWhenOnlySplits() {
        val onlySplits = """
            package=com.example
            apk=split_config.armeabi_v7a.apk sha256=$hashSplit
            apk=config.ru.apk sha256=$hashSplit
        """.trimIndent()
        val backup = BackupManifest.parse(onlySplits)!!
        // Без base.apk установка невозможна: split отдельно PackageInstaller отклонит.
        assertNull(backup.baseApk())
    }

    @Test
    fun parseRejectsUnsafeApkName() {
        val text = """
            package=com.example
            apk=../evil.apk sha256=$hashBase
            apk=a/b.apk sha256=$hashBase
        """.trimIndent()
        assertNull(BackupManifest.parse(text))
    }

    @Test
    fun parseRejectsManifestWithoutPackage() {
        val text = "label=X\napk=base.apk sha256=$hashBase"
        assertNull(BackupManifest.parse(text))
    }

    @Test
    fun parseRejectsManifestWithoutApks() {
        val text = "package=com.example\nversion=1.0\n"
        assertNull(BackupManifest.parse(text))
    }

    @Test
    fun parseAcceptsApkWithoutHashButMarksEmpty() {
        val text = "package=com.example\napk=base.apk"
        val backup = BackupManifest.parse(text)
        assertNotNull(backup)
        assertTrue(backup!!.apks.single().sha256.isEmpty())
        // Пустой хеш не пройдёт verify: это осознанно — восстанавливать вслепую нельзя.
        assertEquals("base.apk", backup.baseApk()?.name)
    }

    @Test
    fun parseIgnoresCommentsAndBlankLines() {
        val text = """
            # комментарий
            package=com.example

            version=1.0
            apk=base.apk sha256=$hashBase
        """.trimIndent()
        val backup = BackupManifest.parse(text)!!
        assertEquals(1, backup.apks.size)
        assertEquals("com.example", backup.pkg)
    }
}
