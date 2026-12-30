package com.evolute.evodeck.core.wheel

/**
 * Детектор двойного нажатия. Агент `evo-keys.js` присылает только SINGLE и
 * LONG, поэтому «двойное» собирается здесь:
 *
 * - SINGLE буферизуется на [windowMs] (350 мс по умолчанию);
 * - второй SINGLE того же keyCode внутри окна даёт DOUBLE, одиночное действие
 *   отменяется;
 * - SINGLE другой кнопки сначала «выталкивает» буфер (одиночное выполняется,
 *   порядок сохраняется), потом буферизуется сам;
 * - LONG выполняется сразу и сбрасывает буфер (накопленное одиночное при этом
 *   выполняется — оно уже состоялось до долгого нажатия).
 *
 * Класс чистый: время приходит из [clock], таймер держит вызывающий. Все
 * методы вызываются из одного потока (в сервисе — с main-лупера).
 *
 * Часы по умолчанию монотонные: настенные на ГУ переводятся (GPS/NTP после старта),
 * и откат во время окна оставил бы одиночное в буфере до следующего нажатия.
 */
class WheelGestureDetector(
    val windowMs: Long = DEFAULT_WINDOW_MS,
    /**
     * Ждать ли второго нажатия для этой кнопки. Если на DOUBLE ничего не назначено,
     * одиночное выполняется сразу, без задержки окна (сервис спрашивает мапинг).
     */
    private val waitsForDouble: (Int) -> Boolean = { true },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L }
) {

    data class Fired(val keyCode: Int, val gesture: WheelGesture)

    private var pendingKey: Int? = null
    private var pendingAt = 0L
    private val out = ArrayList<Fired>(3)

    val hasPending: Boolean get() = pendingKey != null

    /** Кнопка в буфере (для тестов и журнала). */
    val pendingKeyCode: Int? get() = pendingKey

    fun onGesture(keyCode: Int, gesture: WheelGesture): List<Fired> {
        out.clear()
        val now = clock()
        when (gesture) {
            WheelGesture.SINGLE -> {
                val pending = pendingKey
                if (pending == keyCode && now - pendingAt <= windowMs) {
                    pendingKey = null
                    out += Fired(keyCode, WheelGesture.DOUBLE)
                } else {
                    flushPending()
                    if (runCatching { waitsForDouble(keyCode) }.getOrDefault(true)) {
                        pendingKey = keyCode
                        pendingAt = now
                    } else {
                        out += Fired(keyCode, WheelGesture.SINGLE)
                    }
                }
            }
            WheelGesture.LONG -> {
                flushPending()
                out += Fired(keyCode, WheelGesture.LONG)
            }
            // Агент такое не шлёт; если появится — считаем готовым двойным.
            WheelGesture.DOUBLE -> {
                flushPending()
                out += Fired(keyCode, WheelGesture.DOUBLE)
            }
        }
        return out.toList()
    }

    /** Вызывается таймером через [windowMs]: одиночное нажатие подтверждено. */
    fun tick(): List<Fired> {
        out.clear()
        val pending = pendingKey ?: return emptyList()
        if (clock() - pendingAt < windowMs) return emptyList()
        pendingKey = null
        out += Fired(pending, WheelGesture.SINGLE)
        return out.toList()
    }

    /**
     * Через сколько мс одиночное в буфере станет подтверждённым; null — буфер пуст.
     * Таймер вызывающего (Handler, uptime) может сработать на миллисекунду раньше [clock]:
     * тогда [tick] ничего не выдаёт, и таймер нужно поставить снова на этот срок.
     */
    fun dueInMs(): Long? {
        if (pendingKey == null) return null
        return (windowMs - (clock() - pendingAt)).coerceAtLeast(0L)
    }

    /** Выполнить буфер немедленно (остановка сервиса, разрыв сокета). */
    fun flush(): List<Fired> {
        out.clear()
        flushPending()
        return out.toList()
    }

    fun reset() {
        pendingKey = null
        pendingAt = 0L
        out.clear()
    }

    private fun flushPending() {
        val pending = pendingKey ?: return
        pendingKey = null
        out += Fired(pending, WheelGesture.SINGLE)
    }

    companion object {
        /** Окно двойного нажатия: 350 мс — компромисс между отзывчивостью и промахами. */
        const val DEFAULT_WINDOW_MS = 350L
    }
}
