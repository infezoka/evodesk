package com.evolute.evodeck.core.wheel

import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Голосовые действия кнопки 231: что уходит помощнику и что возвращается в журнал. */
class WheelExecutorTest {
    private val ctx: Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
    }
    private val calls = ArrayList<Triple<Int, Boolean, String>>()
    private var answer = WheelVoice.Result(true, "Навигатор: нажимаю голосовой поиск")
    private val executor = WheelExecutor(ctx, CoroutineScope(Dispatchers.Unconfined), {}) { key, silent, arg ->
        calls += Triple(key, silent, arg)
        answer
    }

    @Test
    fun voiceGetsKeyStateAndItsOwnTarget() {
        val r = executor.perform(WheelBinding(WheelAction.VOICE, WheelVoice.TARGET_ALICE), WheelKeys.KEY_VOICE, seraSilent = true)
        assertEquals(listOf(Triple(231, true, "alice")), calls)
        assertEquals(WheelExecutor.Outcome(true, answer.detail), r)
        executor.perform(WheelBinding(WheelAction.VOICE), WheelKeys.KEY_CUSTOMIZE, seraSilent = false)
        assertEquals("без своей цели — общая настройка", Triple(502, false, ""), calls.last())
    }

    /** Отказ остаётся отказом: приложение вместо помощника не открываем, причина целиком. */
    @Test
    fun refusalReachesTheJournal() {
        answer = WheelVoice.Result(false, "приложение Алисы не установлено")
        assertEquals(
            WheelExecutor.Outcome(false, "приложение Алисы не установлено"),
            executor.perform(WheelBinding(WheelAction.VOICE), WheelKeys.KEY_VOICE, seraSilent = true)
        )
        assertEquals(1, calls.size)
    }

    /** Пока Sera отвечает на кнопку сама, второе не запускается. */
    @Test
    fun nothingRunsTogetherWithStockSera() {
        val stock = executor.perform(WheelBinding(WheelAction.ASSISTANT), WheelKeys.KEY_VOICE, seraSilent = false)
        assertTrue(stock.ok && "отвечает штатная Sera" in stock.detail)
        assertFalse(executor.perform(WheelBinding(WheelAction.MUSIC_SEARCH), WheelKeys.KEY_VOICE, seraSilent = false).ok)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun unassignedKeyCallsNobody() {
        assertEquals("не назначено", executor.perform(WheelBinding.EMPTY, WheelKeys.KEY_VOICE, seraSilent = true).detail)
        assertEquals("приложение не выбрано", executor.perform(WheelBinding(WheelAction.APP), WheelKeys.KEY_VOICE, seraSilent = true).detail)
        assertTrue("«Запустить приложение» — не голос", calls.isEmpty())
    }
}
