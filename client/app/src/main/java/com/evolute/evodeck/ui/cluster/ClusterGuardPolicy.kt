package com.evolute.evodeck.ui.cluster

/** Чистое решение сторожа приборки: без Android, чтобы проверять таймлайны в JVM-тестах. */
internal object ClusterGuardPolicy {

    const val GRACE_MS = 6_000L
    private const val STALE_HITS = 2
    private const val CHECK_MS = 1_000L

    enum class Action { WAIT, STOP, RESTORE_PID, RESTORE_TARGET }

    data class State(
        val now: Long,
        val startedAt: Long,
        val bound: Boolean,
        val cleanBye: Boolean,
        val binderSince: Long,
        val binderBeat: Long,
        val binderPid: Int,
        val staleHits: Int,
        val sessionOpen: Boolean
    )

    data class Decision(val action: Action, val staleHits: Int, val delayMs: Long = CHECK_MS)

    /** Считать ли отвязку падением: после restore/чистого BYE второе падение не пишем. */
    fun noteCrashOnUnbind(restoring: Boolean, cleanBye: Boolean, lastBeat: Long): Boolean =
        !restoring && !cleanBye && lastBeat != -1L

    fun decide(s: State): Decision {
        if (s.bound) {
            val grace = s.now - s.startedAt < GRACE_MS || s.now - s.binderSince < GRACE_MS
            val stale = s.binderPid <= 0 || s.now - s.binderBeat > ClusterSafety.STALE_MS
            if (!grace && stale) {
                val hits = s.staleHits + 1
                if (hits < STALE_HITS) return Decision(Action.WAIT, hits)
                // pid неизвестен/битый: killPid(0) ничего не снимет, нужен слой по имени процесса.
                val action = if (s.binderPid > 0) Action.RESTORE_PID else Action.RESTORE_TARGET
                return Decision(action, 0)
            }
            return Decision(Action.WAIT, 0)
        }
        if (s.cleanBye) return Decision(Action.STOP, 0)
        if (s.now - s.startedAt < GRACE_MS) return Decision(Action.WAIT, 0)
        // Сигнала нет при открытой сессии: слой завис до привязки/первой отрисовки.
        return Decision(if (s.sessionOpen) Action.RESTORE_TARGET else Action.STOP, 0)
    }
}
