package com.evolute.evodeck.core.trip

enum class EngineState { ON, OFF, UNKNOWN }

/**
 * Детектор ДВС с гистерезисом: один источник истины для статистики и индикатора.
 *
 * `rpm` берётся из `0x2140016c` (обороты ДВС, подтверждено записями поездок — docs/ENGINE-SIGNALS.md §8);
 * сигнала может не быть — тогда результат `UNKNOWN` — UI обязан показывать «нет сигнала оборотов»,
 * а не «ДВС не работал».
 */
class EngineDetector(
    private val onRpm: Double = 500.0,
    private val offRpm: Double = 300.0,
    private val onHoldMs: Long = 1_000L,
    private val offHoldMs: Long = 2_000L,
    private val gapMs: Long = 5_000L
) {
    var state: EngineState = EngineState.UNKNOWN
        private set
    var starts: Int = 0
        private set
    var startedRunning: Boolean = false
        private set

    private var lastTs = 0L
    private var offSince = 0L
    private var onSince = 0L
    /** Последнее достоверное состояние: после разрыва/ERR не теряем OFF/ON. */
    private var lastKnown: EngineState = EngineState.UNKNOWN

    fun feed(tsMs: Long, rpm: Double?): EngineState {
        if (tsMs <= 0L) return state
        if (lastTs > 0L && tsMs - lastTs > gapMs) {
            // Разрыв: состояние неизвестно, гистерезис начинается заново.
            state = EngineState.UNKNOWN
            offSince = 0L
            onSince = 0L
            lastTs = tsMs
            return state
        }
        lastTs = tsMs
        if (rpm == null || rpm.isNaN()) {
            state = EngineState.UNKNOWN
            offSince = 0L
            onSince = 0L
            return state
        }
        if (state == EngineState.UNKNOWN) {
            if (rpm >= onRpm) {
                when (lastKnown) {
                    EngineState.ON -> {
                        state = EngineState.ON
                        onSince = tsMs
                        offSince = 0L
                    }
                    EngineState.OFF -> {
                        if (onSince == 0L) onSince = tsMs
                        if (tsMs - onSince >= onHoldMs) {
                            state = EngineState.ON
                            starts++
                            lastKnown = EngineState.ON
                            onSince = tsMs
                            offSince = 0L
                        }
                    }
                    EngineState.UNKNOWN -> {
                        // Первое известное состояние: если сразу ON, это не «пуск» в этой поездке.
                        state = EngineState.ON
                        lastKnown = EngineState.ON
                        startedRunning = true
                        onSince = tsMs
                    }
                }
            } else if (rpm < offRpm) {
                state = EngineState.OFF
                lastKnown = EngineState.OFF
                offSince = tsMs
                onSince = 0L
            } else {
                onSince = 0L
            }
            return state
        }
        if (state == EngineState.ON) {
            if (rpm < offRpm) {
                if (offSince == 0L) offSince = tsMs
                if (tsMs - offSince >= offHoldMs) {
                    state = EngineState.OFF
                    lastKnown = EngineState.OFF
                    offSince = tsMs
                    onSince = 0L
                }
            } else {
                offSince = 0L
            }
        } else {
            if (rpm >= onRpm) {
                if (onSince == 0L) onSince = tsMs
                if (tsMs - onSince >= onHoldMs) {
                    state = EngineState.ON
                    if (offSince > 0L) starts++
                    lastKnown = EngineState.ON
                    onSince = tsMs
                    offSince = 0L
                }
            } else {
                onSince = 0L
            }
        }
        return state
    }

    /** Сброс для нового файла/пересчёта CSV. */
    fun reset() {
        state = EngineState.UNKNOWN
        starts = 0
        startedRunning = false
        lastTs = 0L
        offSince = 0L
        onSince = 0L
        lastKnown = EngineState.UNKNOWN
    }

    /** Продолжение после сна: не теряем счётчики и последнее состояние. */
    fun restore(starts: Int, startedRunning: Boolean, lastKnown: EngineState = EngineState.UNKNOWN) {
        this.starts = starts
        this.startedRunning = startedRunning
        this.lastKnown = lastKnown
        this.state = EngineState.UNKNOWN
        this.lastTs = 0L
        this.offSince = 0L
        this.onSince = 0L
    }
}
