package com.evolute.evodeck.core.navi

/**
 * Не чаще раза в [minMs], но последнее событие не теряется: пришло раньше — обработка откладывается, а не отбрасывается. Иначе конец фразы
 * или исчезнувшая камера так и остались бы непрочитанными. Свой на каждый пакет: карта Навигатора шлёт события сплошным потоком и глушила
 * бы остальных.
 */
internal class EventGate(private val minMs: Long) {
    private var lastAt = -minMs
    private var queued = false

    /** Через сколько мс обработать; null — обработка уже стоит в очереди и увидит это событие. */
    @Synchronized
    fun offer(now: Long): Long? {
        if (queued) return null
        queued = true
        return (lastAt + minMs - now).coerceIn(0L, minMs)
    }

    /** Обработка началась: следующее событие снова встанет в очередь. */
    @Synchronized
    fun take(now: Long) {
        queued = false
        lastAt = now
    }
}
