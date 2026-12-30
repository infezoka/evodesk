package com.evolute.evodeck.core.climate

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Транспорт записи. Реализация на машине — [AdapterShellTransport] (SeresPlatformAdapter). */
interface ClimateTransport {
    /** Канал вообще существует в этой сборке/на этой машине. */
    val ready: Boolean

    /** Записать ключ адаптера. Бросает исключение при ошибке транспорта. */
    suspend fun set(key: String, value: String): TransportReply
}

data class TransportReply(val ok: Boolean, val detail: String)

/** Нет канала: всегда отказ. Значение по умолчанию. */
object NoClimateTransport : ClimateTransport {
    override val ready: Boolean = false
    override suspend fun set(key: String, value: String) = TransportReply(false, "нет канала")
}

sealed class ClimateResult {
    data class Sent(val cmd: ClimateCommand, val detail: String) : ClimateResult()
    data class Rejected(val reason: String) : ClimateResult()
    data class Failed(val reason: String) : ClimateResult()

    /**
     * Ответа не дождались (таймаут), но команда уже могла выполниться: транспорт
     * блокирующий и не отменяется. Это не ошибка — ждём readback, не повторяем вслепую.
     */
    data class Unknown(val cmd: ClimateCommand, val reason: String) : ClimateResult()
}

/**
 * Единственная точка записи климата. Перед каждой командой:
 * 1) элемент подтверждён владельцем ([confirmed], протокол в docs/HOME-CARDS.md);
 * 2) канал готов; 3) снимок состояния свежий; 4) ключ из белого списка, значение в диапазоне;
 * 5) по одной команде за раз, с паузой [ClimateLimits.MIN_INTERVAL_MS] (быстрые
 *    нажатия встают в очередь, а не отбиваются «слишком часто»); 6) таймаут.
 * Всё — в журнал ([log]). Ничего не пишет в CarProperty напрямую.
 */
class ClimateController(
    private val transport: ClimateTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    private val writeTimeoutMs: Long = ClimateLimits.WRITE_TIMEOUT_MS,
    /** Только причина отказа до отправки; сам предохранитель стоит в транспорте и от этого значения не зависит. */
    private val gate: () -> ClimateGate = { ClimateGate.OPEN }
) {
    @Volatile
    var confirmed: Set<ClimateControl> = emptySet()

    private val mutex = Mutex()
    @Volatile
    private var lastWriteAt = 0L

    val transportReady: Boolean get() = transport.ready

    /** Сейчас никто не пишет и последняя запись началась не позже [ms] назад. Только чтение. */
    fun quiet(ms: Long): Boolean = !mutex.isLocked && clock() - lastWriteAt >= ms

    fun availability(control: ClimateControl, state: ClimateState): ClimateAvailability =
        ClimatePolicy.availability(control, transport.ready, confirmed, state, clock(), gate())

    suspend fun execute(cmd: ClimateCommand?, state: ClimateState): ClimateResult {
        if (cmd == null) return reject("команда не нужна или небезопасна")
        val av = availability(cmd.control, state)
        if (!av.enabled) return reject("${cmd.control.id}: ${av.reason}")
        ClimateCommands.validate(cmd)?.let { return reject("${cmd.control.id}: $it") }
        // Очередь: второе нажатие ждёт текущую команду, а не получает отказ.
        if (!mutex.tryLock()) {
            val locked = withTimeoutOrNull(QUEUE_WAIT_MS) { mutex.lock(); true } ?: false
            if (!locked) return reject("${cmd.control.id}: очередь команд заполнена")
        }
        try {
            // Пауза между записями — выжидаем, а не отказываем.
            val wait = ClimateLimits.MIN_INTERVAL_MS - (clock() - lastWriteAt)
            if (wait > 0) delay(wait)
            lastWriteAt = clock()
            log("Климат → ${cmd.key}=${cmd.value} (${cmd.control.label})")
            val reply = try {
                withTimeout(writeTimeoutMs) { transport.set(cmd.key, cmd.value) }
            } catch (e: TimeoutCancellationException) {
                return unknown(cmd, "${cmd.key}: таймаут $writeTimeoutMs мс")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return fail("${cmd.key}: ${e.message ?: e.javaClass.simpleName}")
            }
            return if (reply.ok) {
                log("Климат ✓ ${cmd.key}=${cmd.value}: ${reply.detail}")
                ClimateResult.Sent(cmd, reply.detail)
            } else fail("${cmd.key}: ${reply.detail}")
        } finally {
            mutex.unlock()
        }
    }

    private fun reject(reason: String): ClimateResult {
        log("Климат отклонено: $reason")
        return ClimateResult.Rejected(reason)
    }

    private fun fail(reason: String): ClimateResult {
        log("Климат ОШИБКА: $reason")
        return ClimateResult.Failed(reason)
    }

    private fun unknown(cmd: ClimateCommand, reason: String): ClimateResult {
        log("Климат ?: $reason (команда могла выполниться)")
        return ClimateResult.Unknown(cmd, reason)
    }

    private companion object {
        /** Сколько ждём предыдущую команду, прежде чем отбить как переполненную очередь. */
        const val QUEUE_WAIT_MS = 20_000L
    }
}
