package com.evolute.evodeck.scenario

/**
 * Состояние одного триггера между тиками.
 *
 * Защита от срабатывания на первом значении: Change требует известного предыдущего
 * значения, Threshold взводится только после того, как значение побывало вне условия.
 * Пропадание сигнала сбрасывает состояние — после разрыва данных снова нужно «первое значение».
 */
internal class TriggerState(val trigger: Trigger) {

    private var armed = false
    private var pendingSince: Long? = null

    /**
     * Обновить состояние и вернуть true, если триггер сработал в этом тике.
     * [prev] — значения прошлого тика, [cur] — текущие.
     */
    fun update(
        now: Long,
        prev: Map<String, Double>,
        cur: Map<String, Double>,
        events: List<EngineEvent>
    ): Boolean = when (val t = trigger) {
        is Trigger.Event -> events.any(t::matches)
        // Через readSignal, как в условиях: триггер мог быть записан коротким ключом, propId
        // или propId в другом регистре (`0x2140045A`), а карта движка содержит не все написания.
        // Раньше прямой lookup `cur[t.signal]` молча не находил значение — триггер не срабатывал.
        is Trigger.Change -> change(t, readSignal(prev, t.signal), readSignal(cur, t.signal))
        is Trigger.Threshold -> threshold(t, now, readSignal(cur, t.signal))
    }

    private fun change(t: Trigger.Change, p: Double?, c: Double?): Boolean {
        if (p == null || c == null) return false
        if (CmpOp.EQ.test(c, p)) return false
        if (!CmpOp.EQ.test(c, t.to)) return false
        return t.from == null || CmpOp.EQ.test(p, t.from)
    }

    private fun threshold(t: Trigger.Threshold, now: Long, v: Double?): Boolean {
        if (v == null) {
            armed = false; pendingSince = null
            return false
        }
        if (!armed) {
            if (t.op.rearmed(v, t.value, t.hysteresis)) armed = true
            return false
        }
        if (!t.op.test(v, t.value)) {
            pendingSince = null
            return false
        }
        val since = pendingSince ?: now.also { pendingSince = it }
        if (now - since < t.debounceMs) return false
        armed = false; pendingSince = null
        return true
    }
}
