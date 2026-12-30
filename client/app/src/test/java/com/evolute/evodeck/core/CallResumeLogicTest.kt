package com.evolute.evodeck.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallResumeLogicTest {

    private val ym = "YandexMusicLite.KorenskoyR"
    private val kp = "ru.kinopoisk"
    private val bt = "com.android.bluetooth"

    @Test
    fun resumesPlayerPausedJustBeforeCall() {
        val l = CallResumeLogic()
        // LOSS_TRANSIENT пришёл за 0.5 с до PHONE_STATE: плеер уже на паузе.
        assertNull(l.onPhoneState(true, 10_000, null, ym, 9_500))
        assertEquals(ym, l.candidate)
        assertEquals(ym, l.onPhoneState(false, 60_000, null, ym, 9_500))
        assertNull(l.candidate)
    }

    /** M11: пользователь нажал паузу между попытками — повторов больше нет. */
    @Test
    fun userPauseCancelsRetries() {
        val l = CallResumeLogic()
        l.onPhoneState(true, 1_000, ym, ym, 1_000)
        assertEquals(ym, l.onPhoneState(false, 20_000, null, ym, 1_000))
        val gen = l.beginResume()
        assertTrue(l.isCurrent(gen))
        l.userAction()
        assertFalse(l.isCurrent(gen))
        // Новый звонок тоже обрывает продолжение.
        val gen2 = l.beginResume()
        l.onPhoneState(true, 30_000, null, ym, 1_000)
        assertFalse(l.isCurrent(gen2))
    }

    /** Пауза с руля во время звонка: после него не продолжаем, следующий звонок — как обычно. */
    @Test
    fun userActionDuringCallDropsCandidate() {
        val l = CallResumeLogic()
        l.onPhoneState(true, 1_000, ym, ym, 1_000)
        l.userAction()
        l.onPhoneState(true, 2_000, null, ym, 1_500) // OFFHOOK после RINGING кандидата не возвращает
        assertNull(l.onPhoneState(false, 20_000, null, ym, 1_500))
        l.onPhoneState(true, 100_000, ym, ym, 100_000)
        assertEquals(ym, l.onPhoneState(false, 120_000, null, ym, 100_000))
    }

    @Test
    fun resumesKinopoiskNotYandex() {
        val l = CallResumeLogic()
        l.onPhoneState(true, 1_000, kp, kp, 1_000)
        assertEquals(kp, l.onPhoneState(false, 5_000, null, kp, 1_000))
    }

    @Test
    fun nothingPlayingBeforeCallMeansNoResume() {
        val l = CallResumeLogic()
        // Последний раз играло 10 минут назад — пользователь сам поставил паузу.
        l.onPhoneState(true, 600_000, null, ym, 1_000)
        assertNull(l.onPhoneState(false, 700_000, null, ym, 1_000))
    }

    @Test
    fun bluetoothPhoneAudioIsNotResumed() {
        val l = CallResumeLogic()
        l.onPhoneState(true, 1_000, bt, bt, 1_000)
        assertNull(l.candidate)
        assertNull(l.onPhoneState(false, 2_000, null, bt, 1_000))
    }

    @Test
    fun ringingThenOffhookKeepsCandidateAndFillsLate() {
        val l = CallResumeLogic()
        // RINGING: монитор ещё не увидел паузу/игру.
        l.onPhoneState(true, 1_000, null, null, 0)
        assertNull(l.candidate)
        // OFFHOOK (то же «в звонке»): плеер успел отметиться — дозаписываем.
        l.onPhoneState(true, 3_000, null, ym, 2_500)
        assertEquals(ym, l.candidate)
        assertEquals(ym, l.onPhoneState(false, 30_000, null, ym, 2_500))
    }

    @Test
    fun veryLongCallIsNotResumed() {
        val l = CallResumeLogic()
        l.onPhoneState(true, 0, ym, ym, 0)
        assertNull(l.onPhoneState(false, CallResumeLogic.MAX_CALL_MS + 1, null, ym, 0))
    }

    @Test
    fun repeatedIdleDoesNothing() {
        val l = CallResumeLogic()
        assertNull(l.onPhoneState(false, 1_000, ym, ym, 1_000))
        assertFalse(l.inCall)
        l.onPhoneState(true, 2_000, ym, ym, 2_000)
        assertTrue(l.inCall)
        assertEquals(ym, l.onPhoneState(false, 3_000, null, ym, 2_000))
        assertNull(l.onPhoneState(false, 4_000, null, ym, 2_000))
    }

    /** Процесс обновлён посреди разговора: кандидат возвращается, Яндекс Музыка его не подменяет. */
    @Test
    fun restoredCallResumesRememberedPlayer() {
        val l = CallResumeLogic()
        l.restore(kp, 5_000)
        assertTrue(l.inCall)
        l.onPhoneState(true, 6_000, null, ym, 5_900) // повторный OFFHOOK кандидата не меняет
        assertEquals(kp, l.onPhoneState(false, 60_000, null, ym, 5_900))
        // Кого продолжать, неизвестно — после звонка тишина.
        l.restore(null, 100_000)
        assertNull(l.onPhoneState(false, 160_000, null, ym, 1_000))
        l.restore("com.android.bluetooth", 200_000)
        assertNull(l.candidate)
    }
}
