package com.evolute.evodeck.ui.scenario

import com.evolute.evodeck.scenario.Action
import com.evolute.evodeck.scenario.CmpOp
import com.evolute.evodeck.scenario.Condition
import com.evolute.evodeck.scenario.Rule
import com.evolute.evodeck.scenario.RuleActivity
import com.evolute.evodeck.scenario.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

/** Статус правила на карточке и подсказка сухого прогона «нет данных по сигналам». */
class RuleCardStatusTest {

    @Test
    fun activityText_neverOkAndFailure() {
        assertTrue(activityText(null).startsWith("Ещё не срабатывало"))
        val ok = RuleActivity.Entry(3_600_000L + 61_000L, true, listOf("Notify(x)"))
        assertEquals("Сработало в 01:01:01 — выполнено действий: 1", activityText(ok, ZoneOffset.UTC, nowMs = 7_200_000L))
        val bad = RuleActivity.Entry(0L, false, listOf("Feature(a=1.0)", "Feature(doors.unlock=1.0) не выполнено"))
        assertEquals(
            "Сработало в 00:00:00 — не выполнено: Feature(doors.unlock=1.0) не выполнено",
            activityText(bad, ZoneOffset.UTC, nowMs = 0L)
        )
    }

    /** Запись прошлого дня (после ребута) — с датой; ручной запуск — «Запущено вручную». */
    @Test
    fun activityText_otherDayAndManual() {
        val day = 86_400_000L
        val e = RuleActivity.Entry(61_000L, true, listOf("Notify(x)"))
        assertEquals("Сработало 01.01 в 00:01:01 — выполнено действий: 1", activityText(e, ZoneOffset.UTC, nowMs = 3 * day))
        val m = RuleActivity.Entry(3 * day + 5_000L, false, listOf("Feature(sunshade.close=0.0) не выполнено — адаптер: нет ответа"), manual = true)
        assertEquals(
            "Запущено вручную в 00:00:05 — не выполнено: Feature(sunshade.close=0.0) не выполнено — адаптер: нет ответа",
            activityText(m, ZoneOffset.UTC, nowMs = 3 * day + 10_000L)
        )
    }

    @Test
    fun conditionText_andConfirmList() {
        assertEquals("селектор в P", conditionText(Condition.GearP()))
        assertEquals("время 06:30–08:00", conditionText(Condition.TimeRange("06:30", "08:00")))
        val r = Rule(
            "r", "r", true, listOf(Trigger.Event(com.evolute.evodeck.scenario.SystemEvent.TIME)),
            emptyList(),
            listOf(Action.Notify("x"), Action.Feature("sunroof.close_if_open", 0.0))
        )
        val confirm = carActionsForConfirm(r)
        assertEquals(1, confirm.size)
        assertTrue(confirm.single(), confirm.single().contains("Люк"))
    }

    @Test
    fun missingSignals_listsTriggerAndConditionSignalsWithoutData() {
        val r = Rule(
            "r", "r", true,
            listOf(Trigger.Threshold("0x216004b0", CmpOp.LT, 18.0)),
            listOf(
                Condition.Signal("0x21400248", CmpOp.GT, 0.5),
                Condition.Compare("batteryTemp", CmpOp.LT, 18.0),
                Condition.GearP()
            ),
            listOf(Action.Notify("x"))
        )
        // Скорость NaN (как в signalValues без кадра), салон есть, масса и селектор — нет.
        val values = mapOf("0x216004b0" to 15.0, "speed" to Double.NaN)
        assertEquals(listOf("drSeatMass", "gearSel"), missingSignals(r, values))
        assertTrue(missingSignals(r, values + mapOf("0x21400248" to 1.0, "0x21400149" to 15.0)).isEmpty())
    }
}
