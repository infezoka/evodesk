package com.evolute.fogbrake.engine

import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/*
 * Чистые правила обвязки движка (мост, сервис, UI): без Android, покрыты unit-тестами.
 */

/** Строка stdout `EvoCar serve`, важная для движка. */
internal sealed class BridgeEvent {
    /** Watchdog serve сам выключил ПТФ: приложение перестало слать heartbeat. */
    object Failsafe : BridgeEvent()

    /** Watchdog пытался выключить ПТФ, но запись не прошла: лампа может гореть. */
    object FailsafeFail : BridgeEvent()

    /** Эхо записи задних ПТФ: value=1 — ON, иначе OFF. */
    data class FogSet(val on: Boolean) : BridgeEvent()

    /** Эхо записи другого свойства (например, режима света `0x214002df`). */
    object OtherSet : BridgeEvent()

    /** Ошибка команды `EVOCAR_FAIL …` (не путать с `EVOCAR_FAILSAFE`). */
    object Fail : BridgeEvent()

    object Other : BridgeEvent()

    companion object {
        private val ID = Regex("""\bid=(0x[0-9a-fA-F]+)""")
        private val VALUE = Regex("""\bvalue=(\S+)""")

        /**
         * [fogId] — свойство задних ПТФ (`0x214002e1`). Эхо `EVOCAR_SET` приходит на каждую
         * запись, в том числе режима света: «режим 1 (OFF)» нельзя принимать за «ПТФ ON».
         */
        fun parse(line: String, fogId: String): BridgeEvent = when {
            line.startsWith("EVOCAR_FAILSAFE_FAIL") -> FailsafeFail
            line == "EVOCAR_FAILSAFE" || line.startsWith("EVOCAR_FAILSAFE ") -> Failsafe
            line.startsWith("EVOCAR_SET ") -> {
                val id = ID.find(line)?.groupValues?.get(1)?.lowercase()
                if (id != null && id == fogId.lowercase()) {
                    FogSet(VALUE.find(line)?.groupValues?.get(1) == "1")
                } else {
                    OtherSet
                }
            }
            line == "EVOCAR_FAIL" || line.startsWith("EVOCAR_FAIL ") -> Fail
            else -> Other
        }
    }
}

/**
 * Лампа после перезапуска — , если последняя команда была ON не дольше [windowMs] назад.
 * Время настенное (переживает смерть процесса). Если часы ушли назад (ГУ после ребута до
 * синхронизации времени), возраст неизвестен — лампу не считаем, чтобы не погасить
 * ручную: лампу при смерти процесса и так гасит serve (watchdog / OFF при выходе).
 */
internal fun ownLampAfterRestart(
    lastOn: Boolean,
    lastAtWallMs: Long,
    nowWallMs: Long,
    windowMs: Long = 60_000L
): Boolean {
    if (!lastOn || lastAtWallMs <= 0L) return false
    val age = nowWallMs - lastAtWallMs
    return age >= 0L && age < windowMs
}

/**
 * Что записать на диск о долге по свету; null — ничего не писать.
 *
 * Без контроллера (сон, остановка, поздний кадр старого моста) писать нельзя: на диске
 * лежит долг, который следующий запуск обязан вернуть, а «нули» его бы стёрли.
 */
internal fun beamDebtToPersist(
    snap: FogBrakeSnapshot?,
    persistedBeam: Int,
    persistedTrip: Boolean
): Pair<Int, Boolean>? {
    val s = snap ?: return null
    val restore = s.beamRestoreMode ?: 0
    return if (restore == persistedBeam && s.tripActive == persistedTrip) null else restore to s.tripActive
}

/**
 * Cold-start watchdog: пока мост не поднялся, не больше [attempts] повторных стартов на один
 * внешний start(). [restart] получает остаток и передаёт его новому сторожу, если старт
 * пересоздал движок (тогда эта корутина отменяется). Раньше каждый перезапуск заводил свежие
 * 4 попытки — без root-ADB мост пересоздавался каждые 25 с бесконечно, ломая потолок backoff.
 */
internal suspend fun coldStartWatchdog(
    attempts: Int,
    intervalMs: Long,
    done: () -> Boolean,
    restart: (left: Int) -> Unit
) {
    var left = attempts
    while (left > 0) {
        delay(intervalMs)
        if (done()) return
        left--
        restart(left)
    }
}

/** Текст уведомления сервиса: только строка статуса, без detail (он меняется каждый кадр). */
internal fun notificationText(sleeping: Boolean, status: FogBrakeStatus): String =
    if (sleeping) "Сон: ждёт включения зажигания" else status.line

/**
 * Тексты уведомления без повторов. Статус меняется с каждым кадром (ток в detail), а
 * notify() с тем же текстом 5–10 раз в секунду упирается в лимит NotificationManager.
 */
internal fun notificationTexts(status: Flow<FogBrakeStatus>, sleeping: () -> Boolean): Flow<String> =
    status.map { notificationText(sleeping(), it) }.distinctUntilChanged()

/** Ползунок порога рекуперации: 1.0–100.0 кВт с шагом 0.1 (progress 0..[MAX]). */
internal object RegenSlider {
    const val MAX = 990

    fun progressFor(kw: Double): Int = ((kw - 1.0) * 10).roundToInt().coerceIn(0, MAX)

    fun kwFor(progress: Int): Double = 1.0 + progress.coerceIn(0, MAX) / 10.0

    /** Приблизительно, по номиналу 360 В: 1 кВт ≈ 2,78 А. */
    fun ampsFor(kw: Double): Double = (kw / 0.36).coerceIn(2.0, 300.0)

    /** Порог, которым реально пользуется контроллер (сравнение в кВт), а не пересчёт из А. */
    fun shownKw(s: FogBrakeSettings): Double = s.regenOnKw

    /** Настройки с новым порогом включения; выключение — 60% от него (гистерезис). */
    fun withThreshold(s: FogBrakeSettings, kw: Double): FogBrakeSettings {
        val amps = ampsFor(kw)
        return s.copy(
            regenOnA = amps,
            regenOffA = (amps * 0.6).coerceAtLeast(0.5),
            regenOnKw = kw,
            regenOffKw = (kw * 0.6).coerceAtLeast(0.2)
        )
    }
}
