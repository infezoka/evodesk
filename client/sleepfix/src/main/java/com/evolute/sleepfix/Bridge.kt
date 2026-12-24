package com.evolute.sleepfix

import android.content.Context
import com.evolute.sleepfix.adb.Adb
import com.evolute.sleepfix.adb.Doip
import com.evolute.sleepfix.adb.Recipe
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException

/** Итог одной проверки локального ADB. Без Android-классов — логика ожидания покрыта тестами. */
sealed class AdbCheck<out T> {
    /** adbd ответил на `echo ok`; [enabled] — значение `adb_enabled` как есть. */
    data class Up<T>(val session: T, val enabled: String) : AdbCheck<T>()

    /** Соединения нет: adbd не слушает, отказал в ключе или не ответил вовремя. */
    data class Down(val reason: String) : AdbCheck<Nothing>()
}

object AdbWait {

    /** Пауза между попытками подключиться после DoIP: adbd поднимается не сразу. */
    const val PAUSE_MS = 1_500L

    /** Сколько ждать adbd после успешной DoIP-рутины (не дольше общего срока). */
    const val AFTER_DOIP_MS = 15_000L

    /** Строка журнала по первой проверке: «не отвечает» и «adb_enabled=0» — разные причины. */
    fun describe(check: AdbCheck<*>): String = when (check) {
        is AdbCheck.Down -> "adb: 127.0.0.1:${Adb.PORT} не отвечает (${check.reason})"
        is AdbCheck.Up ->
            if (check.enabled == "1") "adb: подключено"
            else "adb: adbd отвечает, но adb_enabled=${check.enabled.ifBlank { "<пусто>" }} — включаем DoIP-рутиной"
    }

    /**
     * Ждать живой adbd после DoIP: повторять [attempt], пока он не ответит или не выйдет срок.
     * Ответивший adbd принимается и при `adb_enabled` ≠ 1 — рутина его уже подняла.
     *
     * @return сессия или null и причина последней неудачи
     */
    fun <T : Any> await(deadline: Deadline, pauseMs: Long = PAUSE_MS, attempt: () -> AdbCheck<T>): Pair<T?, String> {
        var last = "срок вышел до первой попытки"
        var tries = 0
        val session = deadline.retry(pauseMs) {
            tries++
            when (val c = attempt()) {
                is AdbCheck.Up -> c.session
                is AdbCheck.Down -> {
                    last = c.reason
                    null
                }
            }
        }
        return session to if (session != null) "" else "$last (попыток: $tries)"
    }
}

/**
 * Не чаще раза в [MIN_INTERVAL_MS] запускать DoIP-рутину при простом открытии экрана:
 * рутина — сетевой обмен с блоком, а `onResume` бывает часто. Кнопка и BootReceiver
 * ограничением не связаны.
 */
object DoipThrottle {
    const val MIN_INTERVAL_MS = 5 * 60_000L

    @Volatile
    private var lastAttemptMs: Long? = null

    fun allowed(nowMs: Long, lastMs: Long?, intervalMs: Long = MIN_INTERVAL_MS): Boolean =
        lastMs == null || nowMs - lastMs >= intervalMs || nowMs < lastMs

    fun allowedNow(): Boolean = allowed(nowMs(), lastAttemptMs)

    fun mark() {
        lastAttemptMs = nowMs()
    }

    private fun nowMs() = System.nanoTime() / 1_000_000L
}

/**
 * Локальный root-мост.
 *
 * Копия минимума из EvoDeck `core/AdbShell.kt` (`connect`/`ensureAdb`): если ADB выключен
 * (adbd не отвечает на 127.0.0.1:5555 или `adb_enabled` не 1), поднимаем его штатной
 * вендорской DoIP-рутиной `31 01 E0 6A` и подключаемся. Настройки системы приложение
 * само не меняет — `settings get` только читается.
 *
 * Отличия от оригинала: все шаги укладываются в общий срок [Deadline], живость adbd
 * проверяется реальной командой (`Dadb.create` соединения не открывает), а после DoIP
 * подключение повторяется с паузами, пока adbd не поднимется.
 *
 * @param maxShellTimeoutMs верхняя граница ожидания одной shell-команды: в BootReceiver
 *   меньше, чтобы зависшая команда не вывела за лимит broadcast.
 */
class Bridge(
    private val ctx: Context,
    private val maxShellTimeoutMs: Long = 20_000L,
    private val log: (String) -> Unit = {}
) : Closeable {

    private var adb: Adb? = null

    /** Новая сессия и проверка её живости; срок обрезает таймауты подключения и чтения. */
    private fun check(deadline: Deadline): AdbCheck<Adb> {
        if (deadline.expired) return AdbCheck.Down("срок вышел")
        close()
        val fresh = Adb(
            ctx,
            socketTimeout = deadline.cap(maxShellTimeoutMs).coerceAtLeast(1_000L).toInt(),
            connectTimeout = deadline.cap(8_000L).coerceAtLeast(1_000L).toInt()
        )
        try {
            fresh.connect()
        } catch (t: Throwable) {
            fresh.close()
            return AdbCheck.Down(t.message ?: t.javaClass.simpleName)
        }
        fresh.ping()?.let { reason ->
            fresh.close()
            return AdbCheck.Down(reason)
        }
        val enabled = try {
            fresh.shell("settings get global adb_enabled").output.trim()
        } catch (t: Throwable) {
            fresh.close()
            return AdbCheck.Down("settings get: ${t.message ?: t.javaClass.simpleName}")
        }
        adb = fresh
        return AdbCheck.Up(fresh, enabled)
    }

    /**
     * ADB-сессия или исключение с причиной: вызов не из UI-потока.
     *
     * @param allowDoip false — не запускать DoIP-рутину (антидребезг при открытии экрана)
     */
    fun ensureAdb(deadline: Deadline = Deadline.NONE, allowDoip: Boolean = true): Adb {
        val first = check(deadline)
        if (first is AdbCheck.Up && first.enabled == "1") return first.session
        log(AdbWait.describe(first))
        if (first is AdbCheck.Up) {
            // adbd жив, но выключен в настройках: сессией не пользуемся, пока DoIP не включит ADB.
            close()
        }
        if (!allowDoip) {
            throw IOException(
                "ADB недоступен; DoIP-рутина запускалась меньше ${DoipThrottle.MIN_INTERVAL_MS / 60_000L} мин назад — " +
                    "нажмите «Выполнить обслуживание сейчас»"
            )
        }
        if (deadline.expired) throw OutOfTimeException("DoIP-рутина не запускалась")

        val recipe = try {
            Recipe.fromJson(
                JSONObject(ctx.assets.open("recipe.json").bufferedReader().use { it.readText() })
            )
        } catch (e: Throwable) {
            throw IOException("recipe: ${e.message}")
        }
        DoipThrottle.mark()
        if (!Doip { log("doip: $it") }.enable(recipe, deadline.within(DOIP_BUDGET_MS))) {
            if (deadline.expired) throw OutOfTimeException("DoIP-рутина не завершилась")
            throw IOException("не удалось включить ADB: DoIP-рутина не ответила")
        }
        val (session, why) = AdbWait.await(deadline.within(AdbWait.AFTER_DOIP_MS)) { check(deadline) }
        if (session != null) {
            log("adb: подключено после DoIP-рутины")
            return session
        }
        throw IOException("ADB включён DoIP-рутиной, но 127.0.0.1:${Adb.PORT} не ответил: $why")
    }

    override fun close() {
        adb?.close()
        adb = null
    }

    companion object {
        const val DOIP_BUDGET_MS = Maintenance.DOIP_BUDGET_MS

        /** Таймаут одной shell-команды в BootReceiver: 45 с срока + 8 с < 60 с лимита. */
        const val BOOT_SHELL_TIMEOUT_MS = 8_000L
    }
}
