package com.evolute.evodeck.ui.scenario

import com.evolute.evodeck.scenario.SystemEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Редактор предлагает ровно те события, которые выпускает ScenarioRuntime. */
class EditorEventsTest {

    @Test
    fun editorOffersOnlyRuntimeEvents() {
        assertEquals(SystemEvent.RUNTIME, editorEvents())
        assertEquals(
            setOf(SystemEvent.BOOT_READY, SystemEvent.ACC_ON, SystemEvent.TIME),
            editorEvents().toSet()
        )
    }

    @Test
    fun unsupportedEventsAreRejectedByForm() {
        for (e in listOf(SystemEvent.READY, SystemEvent.APP_FOREGROUND)) {
            val (rule, err) = RuleForm(name = "x", triggerKind = TriggerKind.EVENT, event = e, notifyText = "t").build()
            assertNull(rule)
            assertTrue(err.joinToString(), err.any { "не поддерживается" in it })
        }
    }

    @Test
    fun supportedEventsBuild() {
        for (e in editorEvents()) {
            val arg = if (e == SystemEvent.TIME) "08:30" else ""
            val (rule, err) = RuleForm(
                name = "x", triggerKind = TriggerKind.EVENT, event = e, eventArg = arg, notifyText = "t"
            ).build()
            assertTrue("$e: $err", rule != null)
        }
    }
}
