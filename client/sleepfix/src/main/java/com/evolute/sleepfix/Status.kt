package com.evolute.sleepfix

/**
 * То, что показывает экран: считается из ответов машины, без Android-классов.
 * Как выглядит каждое значение, решает интерфейс (`MainActivity`).
 */
data class Status(
    val adbOk: Boolean,
    /** Почему локальный ADB недоступен. */
    val adbError: String? = null,
    val job: FstrimFix.JobState = FstrimFix.JobState.UNKNOWN,
    /** Исходный ответ `get-job-state`: нужен, когда состояние не распознано. */
    val jobRaw: String = "",
    val probe: FstrimFix.Probe? = null,
    val lastRun: FstrimFix.Run? = null
) {
    /** Исправление действует: локальный ADB есть, и задания 808 в очереди нет. */
    val healthy: Boolean
        get() = adbOk && job == FstrimFix.JobState.CANCELLED

    /** Обрезка запланирована или идёт в этой загрузке. */
    val trimPending: Boolean
        get() = probe?.trimPending == true

    /** Возраст последней обрезки в секундах; null — обрезки не было или машина не ответила. */
    fun trimAgeSec(): Long? = probe?.trimAgeSec()
}
