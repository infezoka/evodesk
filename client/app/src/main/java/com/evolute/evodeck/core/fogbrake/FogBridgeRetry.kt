package com.evolute.evodeck.core.fogbrake

import com.evolute.evodeck.core.SelinuxWindowPolicy

/**
 * Чистые решения переподключения моста `EvoCar serve` (JVM-тесты).
 *
 * Проверено 20.12.2026 (1.70, Enforcing): `EvoCar serve` из `u:r:su:s0` падает сразу на
 * `getCarService("property")` — `avc: denied { transfer } carservice_app -> su tclass=binder`,
 * в выводе `EVOCAR_FAIL DeadObjectException: Transaction failed on small parcel`.
 * Если serve запущен в коротком окне `setenforce 0`, после возврата Enforcing
 * `set 0x214002e1 … 1/2`, `get` и `ping` работают.
 */
object FogBridgeRetry {
    /**
     * После ~2 минут неудач — раз в 2 минуты: каждый запуск с окном SELinux тратит
     * одно окно из общей часовой квоты (SelinuxWindowPolicy.MAX_WINDOWS).
     */
    private val STEPS = longArrayOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L, 30_000L, 60_000L, 120_000L)

    /** Сколько ждём `EVOCAR_READY` после запуска serve. */
    const val READY_WAIT_MS = 8_000L

    /** Пауза перед попыткой [attempt] (0 — первая повторная). */
    fun delayMs(attempt: Int): Long = STEPS[attempt.coerceIn(0, STEPS.size - 1)]

    /** Строка serve означает отказ binder (SELinux/мёртвый CarService) — следующий запуск с окном. */
    fun needsWindow(line: String): Boolean =
        (line == "EVOCAR_FAIL" || line.startsWith("EVOCAR_FAIL ") || line.startsWith("EVOCAR_FAILSAFE_FAIL")) &&
            SelinuxWindowPolicy.binderFail(line)

    /** Журналировать неудачу: первую и далее каждую 10-ю, чтобы не засорять журнал. */
    fun shouldLog(attempt: Int): Boolean = attempt == 0 || attempt % 10 == 0
}
