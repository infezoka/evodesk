package com.evolute.evodeck.core.cluster

/**
 * Решает, когда вернуть яркость приборки после смены режима езды. Чистая логика без Android:
 * [ClusterDimKeeper] читает адаптер, зовёт [tick] и выполняет ответ.
 *
 * - Режим сменился → ждём [SETTLE_MS] без новых смен (анимация QNX; переключили ещё раз —
 *   отсчёт заново) → одна запись цели → проверка чтением → при расхождении ещё одна → стоп.
 * - Яркость изменилась без смены режима и держится [FOREIGN_MS] — её поменял человек в штатном
 *   меню: это новая цель, старую не навязываем.
 */
class ClusterDimGuard {

    sealed class Action {
        object None : Action()
        data class ModeChanged(val from: String, val to: String, val bright: Int?) : Action()
        /**
         * Записать [target]. [nudge] — яркость и так читается как [target]: сначала соседнее значение,
         * иначе адаптер может счесть запись повтором и ничего не отправить.
         */
        data class Apply(val target: Int, val nudge: Boolean, val attempt: Int, val before: Int?) : Action()
        data class Done(val target: Int, val attempts: Int) : Action()
        data class GiveUp(val target: Int, val actual: Int?) : Action()
        data class Adopt(val old: Int, val value: Int) : Action()
    }

    private var mode: String? = null
    private var target: Int? = null
    private var targetAt = 0L
    private var changedAt: Long? = null
    private var tries = 0
    private var appliedAt = 0L
    private var foreign: Int? = null
    private var foreignAt = 0L
    /** Значение, с которым машина осталась после наших попыток: человеческим выбором не считаем. */
    private var refused: Int? = null

    /** Ждём окончания анимации или проверяем запись: опрашивать чаще. */
    val pending: Boolean get() = changedAt != null

    fun tick(now: Long, modeNow: String?, bright: Int?, targetNow: Int): Action {
        if (targetNow != target) {
            target = targetNow
            targetAt = now
            foreign = null
            refused = null
        }
        val prev = mode
        if (modeNow != null && modeNow != prev) {
            mode = modeNow
            if (prev != null) {
                changedAt = now
                tries = 0
                foreign = null
                return Action.ModeChanged(prev, modeNow, bright)
            }
        }
        val since = changedAt
        if (since != null) return afterMode(now, since, bright, targetNow)

        if (bright == null || bright == targetNow || now - targetAt < OWN_QUIET_MS) {
            foreign = null
            if (bright == targetNow) refused = null
            return Action.None
        }
        if (bright == refused) return Action.None
        if (bright != foreign) {
            foreign = bright
            foreignAt = now
            return Action.None
        }
        if (now - foreignAt < FOREIGN_MS) return Action.None
        foreign = null
        return Action.Adopt(targetNow, bright)
    }

    /** Принять подпись режима без события: ответил ключ, молчавший при старте. */
    fun rebase(modeNow: String?) {
        mode = modeNow
    }

    private fun afterMode(now: Long, since: Long, bright: Int?, goal: Int): Action {
        if (tries == 0) {
            if (now - since < SETTLE_MS) return Action.None
            tries = 1
            appliedAt = now
            return Action.Apply(goal, nudge = bright == goal, attempt = 1, before = bright)
        }
        if (now - appliedAt < VERIFY_MS) return Action.None
        if (bright == goal) {
            changedAt = null
            return Action.Done(goal, tries)
        }
        if (tries < MAX_TRIES) {
            tries++
            appliedAt = now
            return Action.Apply(goal, nudge = false, attempt = tries, before = bright)
        }
        changedAt = null
        refused = bright
        return Action.GiveUp(goal, bright)
    }

    companion object {
        const val SETTLE_MS = 2_000L
        /** Адаптер отдаёт новое значение с задержкой (см. [ClusterDim.settle]). */
        const val VERIFY_MS = 1_500L
        const val MAX_TRIES = 2
        const val FOREIGN_MS = 6_000L
        const val OWN_QUIET_MS = 5_000L

        /**
         * Подпись режима из нескольких ключей. Пустое чтение не считается сменой: остаётся прежняя
         * часть. null — ни один ключ ещё не ответил.
         */
        fun signature(prev: String?, parts: List<String?>): String? {
            val old = prev?.split('/').orEmpty()
            val now = parts.mapIndexed { i, v -> v?.trim()?.ifEmpty { null } ?: old.getOrNull(i) ?: "?" }
            return if (now.all { it == "?" }) null else now.joinToString("/")
        }

        /**
         * То же, но ключ, ответивший впервые («?» → число), — не смена режима.
         */
        fun sameMode(a: String, b: String): Boolean {
            val x = a.split('/')
            val y = b.split('/')
            return x.size == y.size && x.indices.all { x[it] == y[it] || x[it] == "?" }
        }
    }
}
