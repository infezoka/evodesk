package com.evolute.evodeck.core.seat

import android.os.SystemClock
import com.evolute.evodeck.core.VehicleGateway
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Синхронизация карточек сидений с фактическим уровнем из машины.
 *
 * Команды сидений (`0x2140028d…90`, `0x214002b4…b7`) только на запись, но у каждого
 * канала есть статус только на чтение ([SeatZone.statusId], `0x21400244…47`,
 * `0x2140024c…4f`), который [VehicleGateway] читает в общем потоке. По нему карточка
 * показывает правду и тогда, когда подогрев/вентиляцию включили или выключили
 * штатным окном, и после перезапуска приложения.
 *
 * Лаг статуса после записи EvoDeck: пока команда зоны в работе и ещё [HOLD_MS] после
 * неё, статус зону не трогает — иначе оптимистичный уровень мигнул бы на старый.
 * Внешнее изменение в этой же зоне в окне удержания покажется сразу после окна.
 */
object SeatStatusSync {

    /** Сколько после записи EvoDeck доверяем оптимистичному уровню больше статуса. */
    const val HOLD_MS = 1_500L

    /** Снимок потока старше этого — не синхронизируем (поток стоит/спит). */
    const val STALE_MS = 3_000L

    /** Фактический уровень канала из сырых значений; null — статус не пришёл/битый. */
    fun level(raw: Map<String, Double>, zone: SeatZone, channel: SeatChannel): Int? {
        val v = raw[zone.statusId(channel).lowercase()] ?: return null
        if (v.isNaN() || v.isInfinite()) return null
        return v.roundToInt().coerceIn(0, SeatPresets.MAX_LEVEL)
    }

    /**
     * Чистая функция: состояние зоны после статуса из [raw]. [holding] — зона в окне
     * удержания записи EvoDeck, тогда состояние не меняется. Отсутствующий статус канал
     * не трогает (уровень и known остаются прежними).
     */
    fun apply(
        raw: Map<String, Double>,
        zone: SeatZone,
        current: SeatChannelState,
        holding: Boolean = false
    ): SeatChannelState {
        if (holding) return current
        var out = current
        level(raw, zone, SeatChannel.HEAT)?.let { out = out.copy(heat = it, heatKnown = true) }
        level(raw, zone, SeatChannel.VENT)?.let { out = out.copy(vent = it, ventKnown = true) }
        return out
    }

    /** Свежий ли снимок потока: метка приёма есть и не старше [STALE_MS]. */
    fun fresh(receivedAtMs: Long?, nowMs: Long): Boolean =
        receivedAtMs != null && nowMs - receivedAtMs in 0..STALE_MS

    /** Окно удержания: команда в работе или закончилась меньше [HOLD_MS] назад. */
    fun holding(busy: Int, lastLocalMs: Long?, nowMs: Long): Boolean =
        busy > 0 || (lastLocalMs != null && nowMs - lastLocalMs < HOLD_MS)

    // ------------------------------------------------------------ runtime

    private val busy = ConcurrentHashMap<String, Int>()
    private val lastLocal = ConcurrentHashMap<String, Long>()

    /** Монотонные мс: без android.os, чтобы очередь команд работала и в unit-тестах. */
    private fun monoMs(): Long = System.nanoTime() / 1_000_000L

    /** Зона [key] (`SeatZone.name`): `true` — запись началась, `false` — закончилась. */
    fun hold(key: String, active: Boolean) {
        lastLocal[key] = monoMs()
        if (active) {
            busy.merge(key, 1) { a, b -> a + b }
        } else {
            busy.compute(key) { _, n -> ((n ?: 0) - 1).takeIf { it > 0 } }
        }
    }

    private fun isHolding(key: String): Boolean = holding(busy[key] ?: 0, lastLocal[key], monoMs())

    /** Применить снимок потока ко всем зонам [SeatLevelsRuntime]. Зовётся из UI. */
    fun onVehicle(s: VehicleGateway.State) {
        if (s.raw.isEmpty() || !fresh(s.receivedAtMs, SystemClock.elapsedRealtime())) return
        for (zone in SeatZone.entries) {
            if (level(s.raw, zone, SeatChannel.HEAT) == null && level(s.raw, zone, SeatChannel.VENT) == null) {
                continue
            }
            // Удержание проверяем внутри атомарного update: очередь ставит hold до
            // оптимистичной записи, поэтому старый статус её не перетрёт.
            SeatLevelsRuntime.update(zone.name) { cur -> apply(s.raw, zone, cur, isHolding(zone.name)) }
        }
    }

    /** Сброс для тестов. */
    fun reset() {
        busy.clear()
        lastLocal.clear()
    }
}
