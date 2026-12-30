package com.evolute.evodeck.scenario

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RuleFilesTest {
    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("rules").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun files() = RuleFiles(File(dir, "scenarios_p1.json"), File(dir, "scenarios_p1.bak.json"))

    private fun rule(id: String, cond: List<Condition> = emptyList()) = Rule(
        id, id, true, listOf(Trigger.Event(SystemEvent.BOOT_READY)), cond, listOf(Action.Notify(id))
    )

    @Test
    fun gearPParkValueRoundtrip() {
        val r = rule("p", listOf(Condition.GearP(parkValue = 3.0)))
        val json = RuleStore.encode(listOf(r))
        assertTrue(json, json.contains("parkValue"))
        assertEquals(listOf(r), RuleStore.decode(json))
        // Старый файл без parkValue читается со значением по умолчанию.
        val old = """{"schemaVersion":2,"rules":[{"id":"o","triggers":[{"type":"event","kind":"BOOT_READY"}],
            "conditions":[{"type":"gearP"}],"actions":[{"type":"notify","text":"x"}]}]}"""
        assertEquals(Condition.GearP(15.0), RuleStore.decode(old).single().conditions.single())
    }

    @Test
    fun lenientKeepsValidRulesAroundBrokenOne() {
        val good = RuleStore.encode(listOf(rule("a"), rule("b")))
        val broken = good.replaceFirst("\"rules\":[", "\"rules\":[{\"id\":\"bad\",\"triggers\":[{\"type\":\"magic\"}],\"actions\":[]},")
        val d = RuleStore.decodeLenient(broken)
        assertEquals(listOf("a", "b"), d.rules.map { it.id })
        assertEquals(1, d.errors.size)
        assertTrue(d.errors.single(), d.errors.single().contains("bad"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun lenientStillRejectsNewerSchema() {
        RuleStore.decodeLenient("""{"schemaVersion":${RuleStore.SCHEMA_VERSION + 1},"rules":[]}""")
    }

    @Test
    fun saveLoadRoundtripAndReportsSuccess() {
        val f = files()
        val rules = listOf(rule("a"), rule("p", listOf(Condition.GearP(7.0))))
        assertTrue(f.save(rules))
        assertEquals(rules, f.load())
        assertTrue(f.lastLoadErrors.isEmpty())
        // Повторная запись поверх существующего файла тоже успешна, предыдущая версия — в backup.
        assertTrue(f.save(rules.take(1)))
        assertEquals(rules.take(1), f.load())
        assertTrue(File(dir, "scenarios_p1.bak.json").exists())
        assertFalse(File(dir, "scenarios_p1.json.tmp").exists())
    }

    @Test
    fun brokenElementDoesNotWipeOthersAndIsBackedUp() {
        val file = File(dir, "scenarios_p1.json")
        val good = RuleStore.encode(listOf(rule("a")))
        file.writeText(good.replaceFirst("\"rules\":[", "\"rules\":[{\"id\":\"x\"},"))
        val f = files()
        assertEquals(listOf("a"), f.load().map { it.id })
        assertEquals(1, f.lastLoadErrors.size)
        assertTrue(File(dir, "scenarios_p1.json.corrupt").exists())
    }

    @Test
    fun saveFailureIsReported() {
        // Каталог вместо файла: запись невозможна.
        val target = File(dir, "scenarios_p1.json")
        target.mkdirs()
        File(target, "keep").writeText("x")
        val f = RuleFiles(target, File(dir, "b.json"))
        assertFalse(f.save(listOf(rule("a"))))
    }
}
