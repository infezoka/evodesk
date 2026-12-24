package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.compat.CompatCatalog
import com.evolute.evodeck.core.compat.ProblemText
import com.evolute.evodeck.core.compat.SignalNeed
import com.evolute.evodeck.core.compat.SignalResult
import com.evolute.evodeck.core.compat.SignalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Понятные причины: почему выученная функция не управляется и чего нет на этой прошивке. */
class WriteExplainTest {

    private fun action(id: String) = LearnCatalog.ALL.first { it.id == id }

    @Test
    fun doorLockSaysReadingIsNotControl() {
        val open = WriteExplain.readOnly(action("body.lock"), gate = null)!!
        assertTrue(open.contains("Чтение проверено") && open.contains("это не ошибка обучения"))
        assertTrue("где замок всё-таки есть", open.contains("в сценариях"))
        val closed = WriteExplain.readOnly(action("body.lock"), gate = "прошивка другая")!!
        assertTrue(closed, closed.contains("закрыты"))
        assertTrue(WriteExplain.intro(action("body.lock")).contains("Управлять этой функцией по обучению нельзя"))
    }

    @Test
    fun steeringHeatLeadsToCommandCheck() {
        assertNull("функция в белом списке", WriteExplain.readOnly(action("steering.heat"), null))
        assertTrue(WriteExplain.intro(action("steering.heat")).contains("проверьте команду"))
        assertTrue(WriteExplain.needCheck(staticKnows = false).contains("Проверить команду"))
        assertTrue("проверенная прошивка работает и без обучения", WriteExplain.needCheck(staticKnows = true).contains("должно работать"))
    }

    /** Ни одна функция не остаётся без объяснения. */
    @Test
    fun everyActionIsExplained() {
        for (a in LearnCatalog.ALL) {
            val listed = WriteAllow.of(a.id) != null
            assertEquals(a.id, listed, WriteExplain.readOnly(a, null) == null)
            assertEquals(a.id, listed, WriteExplain.intro(a).contains("проверьте команду"))
        }
    }

    private fun moved(id: String, write: Boolean = true) = id to SignalResult(SignalNeed(id, "x", write), SignalState.MOVED, "N = 0x21400001")

    @Test
    fun movedCommandSaysWhatToDo() {
        val f = CompatCatalog.FEATURES.associateBy { it.title }
        val heat = ProblemText.of(f.getValue("обогрев руля: команда"), mapOf(moved("0x214002c1")))!!
        assertTrue(heat.text, heat.text.startsWith("Обогрев руля") && heat.text.contains("Проверить команду"))
        assertTrue("номера остаются для разработчика", heat.tech.contains("0x214002c1"))
        assertFalse(heat.text.contains("0x"))
        val lock = ProblemText.of(f.getValue("замок дверей: команды"), mapOf(moved("0x21400340"), moved("0x21400341")))!!
        assertTrue(lock.text, lock.text.contains("обучением нельзя"))
        assertNull(ProblemText.of(f.getValue("обогрев руля: команда"), mapOf("0x214002c1" to SignalResult(SignalNeed("0x214002c1", "x", true), SignalState.OK))))
    }

    /** Действия, на которые ссылается список, действительно можно проверить командой. */
    @Test
    fun compatPointsOnlyToWritableActions() {
        for (f in CompatCatalog.FEATURES) for (a in f.learn) assertNotNull("${f.title}: $a", WriteAllow.of(a))
        assertTrue(CompatCatalog.FEATURES.first { it.title.startsWith("замок") }.learn.isEmpty())
    }
}
