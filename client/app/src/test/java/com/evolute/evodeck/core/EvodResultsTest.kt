package com.evolute.evodeck.core

import com.evolute.evodeck.core.InstallVerifier.PkgState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Результаты evod: сразу после установки, после перезапуска EvoDeck, при обрыве ADB. Каждый — один раз. */
class EvodResultsTest {

    /** Машина: файлы результатов, PackageManager и связь. JSON заменён именем заготовки из [json]. */
    private class Car {
        val files = LinkedHashMap<String, String>()
        val archived = ArrayList<String>()
        val json = HashMap<String, EvodJson>()
        var pm: PkgState? = PkgState(137, "a")
        var adb = true
        var archiveWorks = true
        var seen = ""
        var saves = 0

        fun put(id: String, j: EvodJson) {
            json["{$id}"] = j
            files[id] = "{$id}"
        }

        private fun shell(cmd: String): ShellResult {
            if (!adb) throw IOException("closed")
            return ShellResult(0, when {
                cmd.startsWith("stat -c ") -> files.keys.withIndex().joinToString("") { (n, id) -> "${NOW - 100 + n}|${EvoDex.DIR}/evod-$id.json\n" }
                cmd.startsWith("cat ") -> files[Regex("evod-(\\w+)\\.json").find(cmd)!!.groupValues[1]].orEmpty()
                cmd == "echo ok" -> "ok\n"
                cmd.startsWith("mkdir -p ") -> {
                    val id = Regex("evod-(\\w+)\\.json").find(cmd)!!.groupValues[1]
                    if (archiveWorks) files.remove(id)?.let { archived += id }
                    ""
                }
                else -> error("unexpected: $cmd")
            })
        }

        /** Каждый вызов — как новый процесс: общее только сохранённое. */
        fun results() = EvodResults(::shell, { if (adb) pm else null }, { json[it] }, { seen }, { seen = it; saves++ }, { NOW })
        fun reconcile(busy: Set<String> = emptySet()) = results().reconcile(20, busy)
        fun finish(id: String, replaced: Boolean = false) = results().finish(id, files.getValue(id), PKG, 138, { replaced })
    }

    private val ok = EvodJson(v = 0, ok = true, pkg = PKG, versionCode = 138, installedVersionCode = 138, versionName = "1.137")
    private val refused = EvodJson(ok = false, pkg = PKG, versionCode = 138, code = "SIGNATURE", message = "signatures do not match")

    /** Самообновление: процесс убит, результат забирает новый — ровно один раз, даже если архив не удался. */
    @Test
    fun `result after restart is shown once`() {
        for (archive in listOf(true, false)) {
            val c = Car().apply { pm = PkgState(138, "b"); archiveWorks = archive; put("a1", ok) }
            val first = c.reconcile().single()
            assertTrue(first.ok)
            assertEquals("1.137", first.versionName)
            repeat(3) { assertEquals("архив=$archive", emptyList<Any>(), c.reconcile()) }
            assertEquals(!archive, c.files.containsKey("a1"))
        }
    }

    /** Архив не удался, а код отказа после перезапуска читался бы иначе: раньше отказ показывался второй раз. */
    @Test
    fun `result already read by install is not shown again`() {
        val c = Car().apply { archiveWorks = false; put("a1", refused) }
        assertEquals("SIGNATURE", c.finish("a1").code)
        assertEquals(emptyList<Any>(), c.reconcile())
        c.pm = PkgState(138, "b")
        assertEquals("даже если пакет потом обновился иначе", emptyList<Any>(), c.reconcile())
    }

    @Test
    fun `terminal verdict that changes later is not repeated`() {
        val c = Car().apply { archiveWorks = false; put("a1", ok) }
        assertEquals("INCONSISTENT", c.reconcile().single().code)
        c.pm = PkgState(138, "b")
        assertEquals(emptyList<Any>(), c.reconcile())
    }

    /** Установку подтвердил PackageManager, а JSON дописан позже. */
    @Test
    fun `late json of settled job is silent`() {
        val c = Car().apply { pm = PkgState(138, "b") }
        c.results().settle("a1")
        c.put("a1", ok)
        assertEquals(emptyList<Any>(), c.reconcile())
        assertEquals("файл всё равно убран", listOf("a1"), c.archived)
    }

    @Test
    fun `marks of previous versions still count`() {
        val c = Car().apply { put("a1", refused); put("b2", ok); pm = PkgState(138, "b"); seen = "a1|SIGNATURE\nb2|" }
        assertEquals(emptyList<Any>(), c.reconcile())
    }

    /** Не окончательный отказ может смениться настоящим итогом — его показать нужно. */
    @Test
    fun `waiting for user is replaced by final result once`() {
        val c = Car().apply { put("a1", EvodJson(ok = false, pkg = PKG, versionCode = 138, statusName = "PENDING_USER_ACTION")) }
        assertEquals("NEEDS_USER_ACTION", c.reconcile().single().code)
        assertEquals(emptyList<Any>(), c.reconcile())
        assertTrue("файл ждёт", c.files.containsKey("a1"))
        c.pm = PkgState(138, "b")
        assertTrue(c.reconcile().single().ok)
        assertEquals(emptyList<Any>(), c.reconcile())
    }

    // ------------------------------------------------------------ обрыв ADB

    /** evod ответил «успех», и тут пропал ADB: не отказ и не потеря — итог покажет следующий запуск. */
    @Test
    fun `adb lost right after success is settled by reconcile`() {
        val c = Car().apply { put("a1", ok) }
        c.adb = false
        val now = c.finish("a1")
        assertEquals(EvodPolicy.ADB, now.code)
        assertTrue(EvodPolicy.isUnknown(now.code) && EvodPolicy.apkIsFine(now.code))
        assertEquals("без связи reconcile молчит", emptyList<Any>(), c.reconcile())
        c.adb = true
        c.pm = PkgState(138, "b")
        assertTrue(c.reconcile().single().ok)
        assertEquals(emptyList<Any>(), c.reconcile())
    }

    /** Связь пропала между двумя файлами: первый запомнен и второй раз не показывается. */
    @Test
    fun `adb lost in the middle of reconcile keeps what was shown`() {
        val c = Car().apply { archiveWorks = false; put("a1", refused); put("b2", refused) }
        val r = EvodResults(
            shell = { cmd ->
                if (cmd.contains("evod-b2")) c.adb = false
                if (!c.adb) throw IOException("closed")
                ShellResult(0, if (cmd.startsWith("stat")) "${NOW}|${EvoDex.DIR}/evod-a1.json\n${NOW}|${EvoDex.DIR}/evod-b2.json\n" else "{a1}")
            },
            state = { PkgState(137, "a") }, parse = { c.json[it] }, loadSeen = { c.seen }, saveSeen = { c.seen = it }, nowSec = { NOW }
        )
        assertEquals(listOf("a1"), r.reconcile(20, emptySet()).map { it.jobId })
        c.adb = true
        assertEquals(listOf("b2"), c.reconcile().map { it.jobId })
    }

    // ------------------------------------------------------------ разбор

    @Test
    fun `failure is overruled only when package really changed`() {
        val slow = EvodJson(ok = false, pkg = PKG, versionCode = 138, code = "FAILED", cmdOutput = "…\n[timeout 120 s, cmd killed]")
        assertEquals("cmd убит по сроку: итог неизвестен", EvodPolicy.TIMEOUT, Car().apply { put("a1", slow) }.finish("a1").code)
        assertTrue(Car().apply { put("a1", slow) }.finish("a1", replaced = true).ok)
        val cmd = EvodJson(ok = false, code = "FAILED", cmdOutput = "Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]")
        assertTrue("причина не теряется", Car().apply { put("a1", cmd) }.finish("a1").message.contains("INSUFFICIENT_STORAGE"))
    }

    /** Код одинаков сразу после установки и после перезапуска. */
    @Test
    fun `same failure has same code in both paths`() {
        val cases = listOf(
            refused to "SIGNATURE",
            EvodJson(ok = false, pkg = PKG, versionCode = 138, message = "adb install be disabled") to "ROM_BLOCKED",
            EvodJson(ok = false, pkg = PKG, versionCode = 138, statusName = "STORAGE") to "STORAGE",
            EvodJson(ok = false, pkg = PKG, versionCode = 138) to "FAILED"
        )
        for ((j, code) in cases) {
            assertEquals(code, Car().apply { put("a1", j) }.finish("a1").code)
            assertEquals(code, Car().apply { put("a1", j) }.reconcile().single().code)
        }
    }

    @Test
    fun `broken results are reported once and archived`() {
        val c = Car()
        c.files["a1"] = "{обрыв"
        c.files["b2"] = ""
        c.put("c3", EvodJson(v = 9, ok = true))
        c.put("d4", EvodJson(jobId = "x", ok = true))
        c.put("e5", EvodJson(ok = null))
        c.put("f6", EvodJson(ok = true))
        assertEquals(listOf("CORRUPT", "CORRUPT", "UNSUPPORTED", "CORRUPT", "CORRUPT", "CORRUPT"), c.reconcile().map { it.code })
        assertTrue(c.files.isEmpty())
        assertEquals("INTERNAL", Car().apply { files["a1"] = "{обрыв" }.finish("a1").code)
    }

    /** Результат идущей установки reconcile не забирает; старые и лишние только архивирует. */
    @Test
    fun `active job is left to its installer`() {
        val c = Car().apply { put("a1", refused); put("b2", refused) }
        assertEquals(listOf("b2"), c.reconcile(busy = setOf("a1")).map { it.jobId })
        assertTrue(c.files.containsKey("a1"))
        assertEquals("SIGNATURE", c.finish("a1").code)
        assertEquals(emptyList<Any>(), c.reconcile())

        val many = Car().apply { for (n in 1..4) put("x$n", refused) }
        assertEquals(listOf("x3", "x4"), many.results().reconcile(2, emptySet()).map { it.jobId })
        assertEquals(4, many.archived.size)
        val old = EvodResults({ ShellResult(0, if (it.startsWith("stat")) "5|${EvoDex.DIR}/evod-a1.json" else "") }, { null }, { refused }, { "" }, {}, { NOW })
        assertEquals("старше трёх дней", emptyList<Any>(), old.reconcile(20, emptySet()))
    }

    private companion object {
        const val PKG = "com.evolute.evodeck"
        const val NOW = 1_800_000_000L
    }
}
