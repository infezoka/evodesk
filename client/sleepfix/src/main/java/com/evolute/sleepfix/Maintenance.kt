package com.evolute.sleepfix

import com.evolute.sleepfix.adb.Shell
import com.evolute.sleepfix.adb.ShellResult

/**
 * Обслуживание машины через локальный root-ADB: все команды, которые SleepFix выполняет
 * на машине, собраны здесь и в [FstrimFix] (обрезка).
 *
 * Опроса нет: команды выполняются только после загрузки, при открытии экрана и по кнопке.
 * Отложенная обрезка — короткоживущий root-скрипт, см. `FstrimFix.trimCommand`.
 *
 * Работает через [Shell], а не через ADB-сессию напрямую, поэтому вся логика с блокировками
 * проверяется unit-тестами на фейковом shell.
 */
object Maintenance {

    /** Бюджет на DoIP-рутину, когда ADB не отвечает: BootReceiver ограничен по времени. */
    const val DOIP_BUDGET_MS = 25_000L

    /** Сколько ждать итога обрезки, запущенной с кнопки. На машине одна обрезка — около 40 с. */
    const val TRIM_WAIT_MS = 120_000L

    private const val POLL_MS = 2_000L

    enum class TrimOutcome { NOT_NEEDED, STARTED, PENDING, FAILED }

    /**
     * @param delaySec сколько root-скрипт ждёт до обрезки (0 — уже начал)
     */
    data class TrimResult(val outcome: TrimOutcome, val delaySec: Long = 0L, val detail: String = "")

    data class JobCheck(val state: FstrimFix.JobState, val raw: String)

    /** Снимок состояния машины; null — машина не ответила. */
    fun probe(shell: Shell): FstrimFix.Probe? = runCatching {
        FstrimFix.parseProbe(shell.run(FstrimFix.probeCommand()).output)
    }.getOrNull()

    /** Отменить задание 808 и проверить по состоянию. Повтор безопасен. */
    fun cancelJob(shell: Shell): JobCheck {
        // Отмена отсутствующего задания печатает ошибку — это норма: истину говорит состояние.
        runCatching { shell.run(FstrimFix.cancelCommand()) }
        return jobState(shell)
    }

    /** Состояние задания 808 без отмены — для обновления статуса на экране. */
    fun jobState(shell: Shell): JobCheck {
        val r: ShellResult = runCatching { shell.run(FstrimFix.jobStateCommand()) }.getOrNull()
            ?: return JobCheck(FstrimFix.JobState.UNKNOWN, "нет ответа ADB")
        return JobCheck(FstrimFix.parseJobState(r.output), r.output.trim())
    }

    /** Итог, когда общий срок вышел раньше шага [step]: пишем в журнал, что не успели. */
    private fun outOfTime(log: SleepLog, reason: String, step: String): TrimResult {
        log.info("fix[$reason]: не успели за отведённое время — $step пропущено")
        return TrimResult(TrimOutcome.FAILED, detail = "не успели за отведённое время ($step)")
    }

    /**
     * Полный цикл: отмена задания 808 и, если пора, обрезка.
     *
     * `@Synchronized`: BootReceiver и экран живут в одном процессе, два одновременных
     * вызова идут по очереди и не снимают блокировку друг друга.
     *
     * @param force true — «Выполнить обслуживание сейчас»: обрезка независимо от её возраста.
     * @param deadline общий срок: каждый шаг начинается, только если срок не вышел
     * @param onCancelled вызывается сразу после отмены задания 808 (BootReceiver отпускает broadcast)
     */
    @Synchronized
    fun apply(
        shell: Shell,
        force: Boolean,
        log: SleepLog,
        reason: String,
        deadline: Deadline = Deadline.NONE,
        onCancelled: () -> Unit = {}
    ): TrimResult {
        if (deadline.expired) {
            onCancelled()
            return outOfTime(log, reason, "отмена задания 808")
        }
        val job = cancelJob(shell)
        log.info("fix[$reason]: задание 808 → ${job.state}" +
            if (job.state == FstrimFix.JobState.UNKNOWN) " (${job.raw.take(160)})" else "")
        onCancelled()
        if (deadline.expired) return outOfTime(log, reason, "запрос состояния и обрезка")
        val probe = probe(shell)
        if (probe == null) {
            if (deadline.expired) return outOfTime(log, reason, "запрос состояния и обрезка")
            log.err("fix[$reason]: машина не ответила на запрос состояния", IllegalStateException("пустой ответ"))
            return TrimResult(TrimOutcome.FAILED, detail = "машина не ответила на запрос состояния")
        }
        val now = probe.nowSec ?: (System.currentTimeMillis() / 1000L)
        if (!force && !FstrimFix.needsTrim(probe.lastTrimSec, now)) {
            log.info("fix[$reason]: обрезка не нужна, последняя ${FstrimFix.ageText(probe.trimAgeSec())}")
            return TrimResult(TrimOutcome.NOT_NEEDED)
        }
        return startTrim(shell, probe, log, reason, deadline)
    }

    /**
     * Запустить обрезку, если её никто не держит. Блокировка — на машине (mkdir), поэтому
     * два запуска — из BootReceiver и с экрана — не начнут две обрезки. Брошенная
     * блокировка снимается той же командой, но только если её владелец не сменился.
     */
    fun startTrim(
        shell: Shell,
        probe: FstrimFix.Probe,
        log: SleepLog,
        reason: String,
        deadline: Deadline = Deadline.NONE
    ): TrimResult {
        val delay = FstrimFix.trimDelaySec(probe.uptimeSec)
        if (delay == null) {
            log.info("trim[$reason]: uptime недоступен — обрезку не запускаем")
            return TrimResult(TrimOutcome.FAILED, detail = "uptime недоступен")
        }
        val boot = probe.bootId
        if (boot.isNullOrBlank()) {
            log.info("trim[$reason]: boot_id недоступен — обрезку не запускаем")
            return TrimResult(TrimOutcome.FAILED, detail = "boot_id недоступен")
        }
        val state = probe.lockState
        if (state == FstrimFix.LockState.LIVE) {
            log.info("trim[$reason]: обрезка уже запланирована или идёт (pid ${probe.lockPid ?: "ещё не записан"})")
            return TrimResult(TrimOutcome.PENDING)
        }
        val uptime = probe.uptimeSec ?: return TrimResult(TrimOutcome.FAILED, detail = "uptime недоступен")
        val stale = if (state == FstrimFix.LockState.STALE) probe.lockOwner else null
        if (stale != null) {
            log.info("trim[$reason]: снимаем брошенную блокировку (boot ${stale.bootId?.take(8) ?: "?"}, pid ${stale.pid ?: "нет"})")
        }
        if (deadline.expired) return outOfTime(log, reason, "запуск обрезки")
        val before = lastRun(shell)
        val out = runCatching {
            shell.run(FstrimFix.startCommand(FstrimFix.lockUntil(uptime, delay), uptime + delay, boot, delay, stale)).output
        }.getOrNull()
        if (out != null && out.contains("LOCK_BUSY")) {
            // Блокировку держит другой запуск (или брошенную сменил новый владелец) — не трогаем.
            log.info("trim[$reason]: блокировка занята, обрезку не запускаем")
            return TrimResult(TrimOutcome.PENDING)
        }
        val pid = out?.let { FstrimFix.startedPid(it) }
        if (pid == null) {
            releaseIfOurs(shell, boot)
            log.err("trim[$reason]: sm fstrim не запущен", IllegalStateException("ответ shell: «${out?.trim()?.take(120)}»"))
            return TrimResult(TrimOutcome.FAILED, delay, "не удалось запустить скрипт обрезки")
        }
        // Скрипт мог упасть сразу (нет sh, нет прав на каталог): проверяем, что он жив.
        if (!deadline.expired) {
            val verify = runCatching { FstrimFix.parseVerify(shell.run(FstrimFix.verifyCommand()).output) }.getOrNull()
            if (verify != null && !verify.first) {
                val run = lastRun(shell)
                // Обрезка без задержки может закончиться и за секунды — это успех, а не сбой.
                if (delay > 0L || run == null || run == before) {
                    releaseIfOurs(shell, boot, verify.second)
                    log.err("trim[$reason]: скрипт обрезки завершился сразу", IllegalStateException("pid $pid не найден"))
                    return TrimResult(TrimOutcome.FAILED, delay, "скрипт обрезки завершился сразу, подробности в журнале")
                }
            } else if (verify == null) {
                log.info("trim[$reason]: проверка скрипта не ответила, pid $pid")
            }
        }
        log.info(
            "trim[$reason]: " + if (delay > 0L) {
                "запланирована, старт через ${FstrimFix.delayText(delay)} (не раньше 10 мин после загрузки)"
            } else {
                "запущена в фоне"
            } + " (pid $pid)"
        )
        return TrimResult(TrimOutcome.STARTED, delay)
    }

    /** Снять блокировку после неудачного запуска: только если владелец — этот запуск. */
    private fun releaseIfOurs(shell: Shell, boot: String, pid: Long? = null) {
        runCatching { shell.run(FstrimFix.releaseCommand(FstrimFix.LockOwner(boot, pid))) }
    }

    /** Последняя строка `rc=…` журнала обрезки; null — журнал пуст или недоступен. */
    fun lastRun(shell: Shell): FstrimFix.Run? = runCatching {
        FstrimFix.lastRun(shell.run(FstrimFix.logTailCommand()).output)
    }.getOrNull()

    /**
     * Дождаться итога обрезки, которая только что началась (без задержки). null — за
     * [timeoutMs] она не закончилась.
     *
     * @param before итог предыдущей обрезки: старая строка журнала не выдаётся за новую.
     */
    fun awaitTrim(shell: Shell, before: FstrimFix.Run?, timeoutMs: Long, pollMs: Long = POLL_MS): FstrimFix.Run? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val run = lastRun(shell)
            if (run != null && run != before) return run
            if (System.currentTimeMillis() >= deadline) return null
            runCatching { Thread.sleep(pollMs) }
        }
    }
}
