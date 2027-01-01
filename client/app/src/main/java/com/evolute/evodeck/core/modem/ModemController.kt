package com.evolute.evodeck.core.modem

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Связка UI/хранителя с привилегированной частью USB-модема.
 * Все команды идут через apply-скрипт `evo-modem-apply.sh` и `evo-modem.sh`
 * (раскладываются AdbShell.stage в /data/local/tmp/evodeck/apply).
 */
object ModemController {

    const val APPLY_SCRIPT = "evo-modem-apply.sh"
    const val DAEMON_SCRIPT = "evo-modem.sh"
    private const val STATE_READ = "cat ${ModemStore.STATE_PATH} 2>/dev/null"
    private const val KEEP_INTERVAL_MS = 60_000L

    private val ensuring = AtomicBoolean(false)
    @Volatile private var lastEnsureAt = 0L

    /** Вызывается из Applier для тумблера `modem`. */
    @Synchronized
    fun applyToggle(ctx: Context, on: Boolean, deadline: Deadline = Deadline.NONE): String {
        val app = ctx.applicationContext
        val cur = ModemStore.load(app).copy(enabled = on)
        ModemStore.save(app, cur)
        val dl = if (deadline.unlimited) Deadline.after(45_000L) else deadline
        return try {
            Applier.shell(app, ModemStore.writeConfigCommand(cur), dl)
            val out = Applier.applyScript(app, APPLY_SCRIPT, dl, if (on) "on" else "off")
            Journal.line("modem: ${if (on) "вкл" else "выкл"} — ${out.trim().lines().lastOrNull().orEmpty()}")
            out
        } catch (t: Throwable) {
            // Ошибка включения не должна оставлять тумблер/конфиг включёнными:
            // иначе UI и хранитель продолжают считать функцию активной.
            if (on) {
                val off = cur.copy(enabled = false)
                runCatching { ModemStore.save(app, off) }
                runCatching {
                    Applier.shell(app, ModemStore.writeConfigCommand(off), Deadline.after(8_000L))
                }
            }
            throw java.io.IOException(t.message ?: t.javaClass.simpleName, t)
        }
    }

    /** Сохранить настройки и применить без перезагрузки ГУ. */
    @Synchronized
    fun saveAndApply(ctx: Context, settings: ModemSettings): String {
        val app = ctx.applicationContext
        val s = settings.sanitized()
        ModemStore.save(app, s)
        val dl = Deadline.after(45_000L)
        Applier.shell(app, ModemStore.writeConfigCommand(s), dl)
        // Выключенная функция — никакого запуска: только сохранить параметры.
        val out = if (s.enabled) {
            Applier.applyScript(app, APPLY_SCRIPT, dl, "restart")
        } else {
            Applier.applyScript(app, APPLY_SCRIPT, dl, "apply")
        }
        Journal.line("modem: настройки сохранены — ${out.trim().lines().lastOrNull().orEmpty()}")
        return out
    }

    @Synchronized
    fun restart(ctx: Context): String {
        val app = ctx.applicationContext
        val s = ModemStore.load(app)
        if (!s.enabled) return "функция выключена"
        val dl = Deadline.after(45_000L)
        Applier.shell(app, ModemStore.writeConfigCommand(s), dl)
        val out = Applier.applyScript(app, APPLY_SCRIPT, dl, "restart")
        Journal.line("modem: перезапуск — ${out.trim().lines().lastOrNull().orEmpty()}")
        return out
    }

    /** Чтение состояния для UI/индикатора. */
    fun readState(ctx: Context): ModemState {
        val enabled = ModemStore.isEnabled(ctx)
        if (!enabled) return ModemState(enabled = false, stage = "disabled")
        val raw = runCatching {
            Applier.shell(ctx.applicationContext, STATE_READ, Deadline.after(8_000L))
        }.getOrDefault("")
        return ModemStateParser.parse(raw).copy(enabled = true)
    }

    /** Хранитель: раз в минуту проверяет, что демон и хук индикатора живы (после SystemUI/ребута). */
    fun ensureAsync(ctx: Context) {
        val app = ctx.applicationContext
        if (!ModemStore.isEnabled(app)) return
        val now = SystemClock.elapsedRealtime()
        if (lastEnsureAt != 0L && now - lastEnsureAt < KEEP_INTERVAL_MS) return
        if (!ensuring.compareAndSet(false, true)) return
        lastEnsureAt = now
        Thread({
            try {
                // Конфиг уже записан при включении/сохранении; здесь только проверяем демон и хук.
                synchronized(ModemController) {
                    Applier.applyScript(app, APPLY_SCRIPT, Deadline.after(45_000L), "apply")
                }
            } catch (t: Throwable) {
                Journal.err("modem: хранитель", t)
            } finally {
                ensuring.set(false)
            }
        }, "evodeck-modem-ensure").apply { isDaemon = true }.start()
    }

    /** Список входящих SMS (AT-порт или HiLink Web API — выбирает скрипт). */
    fun smsList(ctx: Context): List<ModemSmsMessage> {
        if (!ModemStore.isEnabled(ctx)) throw IllegalStateException("функция USB-модема выключена")
        val raw = Applier.shell(
            ctx.applicationContext,
            "sh '/data/local/tmp/evodeck/apply/$DAEMON_SCRIPT' sms-list",
            Deadline.after(30_000L)
        )
        val trimmed = raw.trim()
        if (trimmed.contains("MODEM_ERR")) {
            throw IllegalStateException(trimmed.lines().firstOrNull { it.contains("MODEM_ERR") }.orEmpty())
        }
        if (trimmed.startsWith("<")) return ModemAtCodec.parseHilinkSms(trimmed)
        return ModemAtCodec.parseSmsList(trimmed)
    }

    /** Отправка SMS. Возвращает краткий ответ модема. */
    fun sendSms(ctx: Context, number: String, text: String): String {
        if (!ModemStore.isEnabled(ctx)) throw IllegalStateException("функция USB-модема выключена")
        val n = number.trim().filter { it.isDigit() || it == '+' }
        if (n.length < 3) throw IllegalArgumentException("неверный номер")
        if (text.isBlank()) throw IllegalArgumentException("пустой текст SMS")
        val hex = ModemAtCodec.toUcs2Hex(text)
        val b64 = android.util.Base64.encodeToString(text.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val cmd = "sh '/data/local/tmp/evodeck/apply/$DAEMON_SCRIPT' sms-send " +
            ModemStore.shellQuote(n) + " " + ModemStore.shellQuote(hex) + " " + ModemStore.shellQuote(b64)
        val out = Applier.shell(ctx.applicationContext, cmd, Deadline.after(45_000L)).trim()
        val last = out.lines().lastOrNull { it.isNotBlank() }.orEmpty()
        if (out.contains("MODEM_ERR")) throw IllegalStateException(last)
        if (last.isEmpty()) throw IllegalStateException("модем не ответил")
        if (out.contains("ERROR") || !out.contains("OK")) throw IllegalStateException(last.ifEmpty { "модем вернул ERROR" })
        return last
    }

    /** Отправка USSD и текст ответа оператора. */
    fun sendUssd(ctx: Context, code: String): String {
        if (!ModemStore.isEnabled(ctx)) throw IllegalStateException("функция USB-модема выключена")
        val c = code.trim()
        if (c.isEmpty()) throw IllegalArgumentException("пустой USSD-код")
        val hex = ModemAtCodec.toUcs2Hex(c)
        val b64 = android.util.Base64.encodeToString(c.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val cmd = "sh '/data/local/tmp/evodeck/apply/$DAEMON_SCRIPT' ussd " + ModemStore.shellQuote(hex) + " " + ModemStore.shellQuote(b64)
        val out = Applier.shell(ctx.applicationContext, cmd, Deadline.after(45_000L))
        if (out.contains("MODEM_ERR")) {
            throw IllegalStateException(out.trim().lines().firstOrNull { it.contains("MODEM_ERR") }.orEmpty())
        }
        val b64m = Regex("MODEM_USSD_B64:([A-Za-z0-9+/=]+)").find(out)
        if (b64m != null) {
            val decoded = String(android.util.Base64.decode(b64m.groupValues[1], android.util.Base64.DEFAULT), Charsets.UTF_8)
            if (decoded.isNotBlank()) return decoded
        }
        val text = ModemAtCodec.parseUssd(out)
        if (text.isNullOrBlank()) {
            val status = Regex("""\+CUSD:\s*(\d+)""").find(out)?.groupValues?.get(1)
            val tail = out.trim().lines().lastOrNull { it.isNotBlank() }.orEmpty()
            throw IllegalStateException(
                when (status) {
                    "4" -> "USSD не поддерживается модемом"
                    "1" -> "USSD-запрос отклонён"
                    null -> tail.ifEmpty { "ответ USSD не получен" }
                    else -> "USSD: код $status"
                }
            )
        }
        return text
    }
}
