package com.evolute.evodeck.core.fs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистые функции [RootFs]: разбор /proc/mounts, stat-вывода и нормализация путей.
 * Сам shell на этой машине недоступен — команды проверяются на ГУ вручную.
 */
class RootFsTest {

    // ---------------------------------------------------------------- mounts

    @Test
    fun parseMountsKeepsUsbAndDeduplicatesByVolume() {
        val text = """
            /dev/block/vold/public:179,65 /mnt/media_rw/1A2B-3C4D vfat rw,relatime 0 0
            /dev/block/vold/public:179,65 /storage/1A2B-3C4D vfat rw 0 0
            /dev/block/vold/public:179,66 /mnt/media_rw/5E6F-7A8B exfat rw 0 0
            /dev/block/sda1 /data f2fs rw 0 0
        """.trimIndent()

        val roots = RootFs.parseMounts(text)

        // Том 1A2B смонтирован дважды — оставляем /storage, второй не дублируем.
        assertEquals(2, roots.size)
        assertEquals(
            listOf("/storage/1A2B-3C4D", "/mnt/media_rw/5E6F-7A8B"),
            roots.map { it.path }
        )
        assertTrue(roots.all { it.removable })
        assertEquals("USB 1A2B-3C4D", roots.first().label)
    }

    @Test
    fun parseMountsFiltersEmulatedSelfAndSdcard0() {
        val text = """
            /dev/fuse /storage/emulated fuse rw 0 0
            /dev/fuse /storage/self/primary fuse rw 0 0
            /dev/fuse /storage/emulated/0 sdcardfs rw 0 0
            /dev/block/mmcblk0p1 /storage/sdcard0 vfat rw 0 0
            /dev/fuse /storage/1A2B-3C4D fuse rw 0 0
            tmpfs /storage/emulated tmpfs rw 0 0
        """.trimIndent()

        val roots = RootFs.parseMounts(text)

        assertEquals(1, roots.size)
        assertEquals("/storage/1A2B-3C4D", roots.first().path)
    }

    @Test
    fun parseMountsAcceptsNtfsAndIgnoresNoise() {
        val text = """
            /dev/sda1 /mnt/media_rw/0A1B-2C3D ntfs3 rw 0 0
            /dev/sdb1 /storage/AB12-CD34 ntfs rw 0 0
            broken line without fields
            #
        """.trimIndent()

        val roots = RootFs.parseMounts(text)

        assertEquals(listOf("/mnt/media_rw/0A1B-2C3D", "/storage/AB12-CD34"), roots.map { it.path })
    }

    // ------------------------------------------------------------------ stat

    @Test
    fun parseStatUnderstandsTypesAndSpacesInNames() {
        val text = """
            directory|4096|1700000000|/storage/1A2B/DCIM
            regular file|1234|1700000001|/storage/1A2B/Моя схема.apk
            regular empty file|0|1700000003|/storage/1A2B/.nomedia
            regular file|99|1700000002|/storage/1A2B/pipe|inside.apk
        """.trimIndent()

        val list = RootFs.parseStat(text)

        assertEquals(4, list.size)
        val dir = list.first()
        assertTrue(dir.dir)
        assertEquals("DCIM", dir.name)
        assertEquals(4096L, dir.size)

        val spaced = list.first { it.name == "Моя схема.apk" }
        assertFalse(spaced.dir)
        assertEquals(1234L, spaced.size)
        assertEquals(1700000001L, spaced.mtimeSec)

        // Имя с '|' не должно разваливать разбор: split с limit 4.
        assertTrue(list.any { it.name == "pipe|inside.apk" })

        // Пустой файл — тоже файл, а не «нет размера».
        val empty = list.first { it.name == ".nomedia" }
        assertFalse(empty.dir)
        assertEquals(0L, empty.size)
    }

    @Test
    fun parseStatSkipsGarbageLines() {
        val text = """
            find: '/storage/gone': No such file or directory
            directory|4096|1700000000|/storage/1A2B/DCIM

        """.trimIndent()

        val list = RootFs.parseStat(text)

        assertEquals(1, list.size)
        assertEquals("DCIM", list.first().name)
    }

    // ------------------------------------------------------------- normalize

    @Test
    fun normalizeAcceptsAllowedRoots() {
        assertEquals("/storage/emulated/0/Download", RootFs.normalize("/storage/emulated/0/Download"))
        assertEquals("/storage/1A2B-3C4D/My Dir", RootFs.normalize("/storage/1A2B-3C4D/My Dir"))
        assertEquals("/mnt/media_rw/1A2B-3C4D/a", RootFs.normalize("/mnt/media_rw/1A2B-3C4D/a"))
        assertEquals("/sdcard", RootFs.normalize("/sdcard"))
        assertEquals("/sdcard/Download", RootFs.normalize("/sdcard/Download"))
    }

    @Test
    fun normalizeCollapsesSloppySeparators() {
        assertEquals("/storage/emulated/0", RootFs.normalize("//storage//emulated/./0/"))
        assertEquals("/storage/emulated/0/a", RootFs.normalize("/storage/emulated/0/a/."))
    }

    @Test
    fun normalizeRejectsTraversalAndForeignRoots() {
        assertNull(RootFs.normalize("/storage/emulated/0/../../data"))
        assertNull(RootFs.normalize("../storage/emulated/0"))
        assertNull(RootFs.normalize("storage/emulated/0"))
        assertNull(RootFs.normalize("/data/local/tmp"))
        assertNull(RootFs.normalize("/sdcardfoo"))
        assertNull(RootFs.normalize("/storage"))
        assertNull(RootFs.normalize(""))
        assertNull(RootFs.normalize("/storage/emulated/0/ok\u0000evil"))
    }

    // ------------------------------------------------------------------ sort

    @Test
    fun sortPutsDirectoriesFirstAndIgnoresCase() {
        val list = listOf(
            RootFs.Entry("b.txt", "/x/b.txt", false, 1, 0),
            RootFs.Entry("Zeta", "/x/Zeta", true, 0, 0),
            RootFs.Entry("a.txt", "/x/a.txt", false, 2, 0),
            RootFs.Entry("alpha", "/x/alpha", true, 0, 0)
        )

        val sorted = RootFs.sort(list)

        assertEquals(listOf("alpha", "Zeta", "a.txt", "b.txt"), sorted.map { it.name })
        assertTrue(sorted.take(2).all { it.dir })
    }
}
