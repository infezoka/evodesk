package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Держатели потока VehicleGateway: уход одного экрана не гасит поток остальным. */
class FeedOwnersTest {

    @Test
    fun emptyIsNotWanted() {
        assertFalse(FeedOwners().wanted)
    }

    @Test
    fun releaseOfOneKeepsOthers() {
        val o = FeedOwners().add("home").add(VehicleGateway.DEFAULT_OWNER)
        val left = o.remove("home")
        assertTrue("голос/дашборд держат поток", left.wanted)
        assertEquals(setOf(VehicleGateway.DEFAULT_OWNER), left.names)
    }

    @Test
    fun lastReleaseStops() {
        val o = FeedOwners().add("home").remove("home")
        assertFalse(o.wanted)
    }

    @Test
    fun repeatedAddIsOneHolder() {
        val o = FeedOwners().add("home").add("home")
        assertEquals(1, o.names.size)
        assertFalse(o.remove("home").wanted)
    }

    @Test
    fun releaseOfUnknownIsNoop() {
        val o = FeedOwners().add("signal-lab")
        assertSame(o, o.remove("home"))
        assertTrue(o.wanted)
    }

    /** Постоянный держатель потока всегда имеет имя: без имени он не отпускается до конца процесса. */
    @Test
    fun persistentHoldersAreNamed() {
        val roots = listOf(File("src/main/java"), File("app/src/main/java")).filter { it.isDirectory }
        assertTrue("исходники не найдены", roots.isNotEmpty())
        val call = Regex("""VehicleGateway\.start\s*\(""")
        val bad = ArrayList<String>()
        for (root in roots) {
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
                val text = f.readText()
                    .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
                    .replace(Regex("""//[^\n]*"""), "")
                call.findAll(text).forEach { m ->
                    var i = m.range.last + 1
                    var depth = 1
                    while (i < text.length && depth > 0) {
                        when (text[i]) {
                            '(', '{', '[' -> depth++
                            ')', '}', ']' -> depth--
                        }
                        i++
                    }
                    val args = text.substring(m.range.last + 1, (i - 1).coerceAtLeast(m.range.last + 1))
                    val compact = args.replace(Regex("""\s+"""), "")
                    if ("owner" !in args && "persistent=false" !in compact) {
                        val line = text.substring(0, m.range.first).count { it == '\n' } + 1
                        bad += "${f.path}:$line: start без имени держателя"
                    }
                }
            }
        }
        assertTrue("Держатели потока без имени:\n" + bad.joinToString("\n"), bad.isEmpty())
    }
}
