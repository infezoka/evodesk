package com.evolute.evodeck.core.cluster.media

/**
 * Момент начала паузы для [MediaCardPolicy.CLEAR_AFTER_PAUSE_MS].
 *
 * Зачем отдельная чистая функция: мост `ClusterMediaBridge` живёт в процессе `:cluster`
 * и поднимается в произвольный момент — в том числе когда музыка **уже** на паузе.
 * Если считать `pausedAt == 0` признаком «пауза не начата», `pausedFor` навсегда
 * остаётся нулём, и обложка навсегда остаётся приглушённой (DIM), хотя должна
 * исчезнуть через минуту. Поэтому при старте на паузе отсчёт начинается со «сейчас».
 *
 * Всё детерминировано: время передаётся снаружи, поэтому покрыто unit-тестами.
 */
object PauseClock {

    /**
     * Стартовое значение: играет — 0, пауза — [now].
     * Позже `MediaCardPolicy` сама решит, что без трека/обложки показывать нечего.
     */
    fun initial(now: Long, playing: Boolean): Long = if (playing) 0L else now

    /**
     * Новое значение по очередному состоянию сессии.
     *
     * @param previous значение с прошлого тика (0 — пауза ещё не учитывалась)
     * @param startedPlaying играло на прошлом тике
     * @param sameTrack это тот же трек (пакет + название + исполнитель)
     * @param playing играет сейчас
     *
     * Переход «пауза A → пауза B» — это новая пауза: иначе обложка нового трека
     * скрылась бы сразу, потому что срок истёк у предыдущего.
     */
    fun update(
        now: Long,
        previous: Long,
        startedPlaying: Boolean,
        sameTrack: Boolean,
        playing: Boolean
    ): Long {
        if (playing) return 0L
        // Пауза продолжается на том же треке: срок считается от её начала.
        if (!startedPlaying && sameTrack) return previous.takeIf { it > 0L } ?: now
        // Только что остановилось или трек сменился на паузе — отсчёт с текущего момента.
        return now
    }
}
