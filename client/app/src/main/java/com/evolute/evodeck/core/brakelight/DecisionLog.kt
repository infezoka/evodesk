package com.evolute.evodeck.core.brakelight

/**
 * Журнал решений контроллера (docs/BRAKE-LIGHTS.md, 5.3): кольцевой буфер в памяти.
 * Запись делается ДО вызова актуатора. Потокобезопасен.
 */
class DecisionLog(private val capacity: Int = 500) {
    private val buf = ArrayDeque<String>()

    @Synchronized
    fun add(nowMs: Long, text: String) {
        if (buf.size >= capacity) buf.removeFirst()
        buf.addLast("t=$nowMs $text")
    }

    @Synchronized
    fun lines(): List<String> = buf.toList()

    @Synchronized
    fun last(n: Int): List<String> = buf.toList().takeLast(n)

    @Synchronized
    fun lastOrNull(): String? = buf.lastOrNull()

    @Synchronized
    fun clear() = buf.clear()
}
