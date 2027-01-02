package com.evolute.evodeck.core.modem

import android.content.Context
import android.os.SystemClock
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import java.io.File
import java.io.IOException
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


    private fun isAdbDrop(t: Throwable): Boolean {
        var c: Throwable? = t
        while (c != null) {
            val msg = c.message.orEmpty()
            if (c is java.io.EOFException || c is java.net.SocketException ||
                msg.contains("EOFException") || msg.contains("Connection reset") || msg.contains("Broken pipe")
            ) return true
            c = c.cause
        }
        return false
    }

    /** Кратковременный обрыв ADB-сеанса: один повтор после переподключения. */
    private fun <T> withAdbRetry(app: Context, block: () -> T): T {
        return try {
            block()
        } catch (t: Throwable) {
            if (!isAdbDrop(t)) throw t
            runCatching { Applier.adbReady(app, Deadline.after(5_000L)) }
            Thread.sleep(250)
            block()
        }
    }

    /** Запись конфига через push файла: пароль не попадает в argv shell. */
    private fun writeConfig(app: Context, settings: ModemSettings, deadline: Deadline) {
        val local = File(app.cacheDir, "modem.conf.${System.nanoTime()}")
        val remote = "/data/local/tmp/evodeck/priv/.modem.conf.${System.nanoTime()}"
        var moved = false
        try {
            local.writeText(ModemStore.toConfigText(settings))
            withAdbRetry(app) { Applier.shell(app, "mkdir -p /data/local/tmp/evodeck/priv && chmod 700 /data/local/tmp/evodeck/priv", deadline) }
            val err = withAdbRetry(app) { Applier.pushFile(app, local, remote, 600, deadline) }
            if (err != null) throw IOException("запись конфига: $err")
            val out = withAdbRetry(app) {
                Applier.shell(
                    app,
                    "chmod 600 ${ModemStore.shellQuote(remote)} && mv -f ${ModemStore.shellQuote(remote)} ${ModemStore.shellQuote(ModemStore.CONFIG_PATH)} && rm -f /data/local/tmp/evodeck/run/modem.conf && echo EVOMOD_CONF_OK",
                    deadline
                )
            }
            if (!out.contains("EVOMOD_CONF_OK")) throw IOException("запись конфига: нет подтверждения")
            moved = true
        } finally {
            local.delete()
            if (!moved) {
                runCatching { Applier.shell(app, "rm -f ${ModemStore.shellQuote(remote)}", Deadline.after(2_000L)) }
            }
        }
    }

    /** Запись профиля конкретного модема через push: пароль не попадает в argv shell. */
    private fun writeProfile(app: Context, key: String, settings: ModemSettings, deadline: Deadline) {
        val path = ModemStore.profilePath(key) ?: return
        val local = File(app.cacheDir, "modem-profile.${System.nanoTime()}")
        val remote = "/data/local/tmp/evodeck/priv/modem-profiles/.profile.${System.nanoTime()}"
        var moved = false
        try {
            local.writeText(ModemStore.toProfileText(settings))
            withAdbRetry(app) { Applier.shell(app, "mkdir -p ${ModemStore.shellQuote(ModemStore.PROFILE_DIR)} && chmod 700 ${ModemStore.shellQuote(ModemStore.PROFILE_DIR)}", deadline) }
            val err = withAdbRetry(app) { Applier.pushFile(app, local, remote, 600, deadline) }
            if (err != null) throw IOException("запись профиля: $err")
            val out = withAdbRetry(app) {
                Applier.shell(
                    app,
                    "chmod 600 ${ModemStore.shellQuote(remote)} && mv -f ${ModemStore.shellQuote(remote)} ${ModemStore.shellQuote(path)} && echo EVOMOD_PROFILE_OK",
                    deadline
                )
            }
            if (!out.contains("EVOMOD_PROFILE_OK")) throw IOException("запись профиля: нет подтверждения")
            moved = true
        } finally {
            local.delete()
            if (!moved) {
                runCatching { Applier.shell(app, "rm -f ${ModemStore.shellQuote(remote)}", Deadline.after(2_000L)) }
            }
        }
    }

    private fun removeProfileFile(app: Context, key: String, deadline: Deadline) {
        val path = ModemStore.profilePath(key) ?: return
        withAdbRetry(app) { Applier.shell(app, "rm -f ${ModemStore.shellQuote(path)}", deadline) }
    }

    private fun configEnabled(app: Context): Boolean? {
        val out = runCatching {
            Applier.shell(
                app,
                "grep -m1 '^enabled=' ${ModemStore.shellQuote(ModemStore.CONFIG_PATH)} 2>/dev/null",
                Deadline.after(5_000L)
            )
        }.getOrDefault("")
        return when {
            out.contains("enabled=1") -> true
            out.contains("enabled=0") -> false
            else -> null
        }
    }

    /** Вызывается из Applier для тумблера `modem`; профили модемов не трогает. */
    @Synchronized
    fun applyToggle(ctx: Context, on: Boolean, deadline: Deadline = Deadline.NONE): String {
        val app = ctx.applicationContext
        // UI/дашборд могли уже перезаписать f_modem: прежнее применённое значение берём из конфига.
        val prevEnabled = configEnabled(app) ?: !on
        val prev = ModemSettings(enabled = prevEnabled)
        val cur = prev.copy(enabled = on)
        ModemStore.setEnabledPref(app, on)
        val dl = if (deadline.unlimited) Deadline.after(45_000L) else deadline
        return try {
            writeConfig(app, cur, dl)
            val out = withAdbRetry(app) { Applier.applyScript(app, APPLY_SCRIPT, dl, if (on) "on" else "off") }
            Journal.line("modem: ${if (on) "вкл" else "выкл"} — ${out.trim().lines().lastOrNull().orEmpty()}")
            out
        } catch (t: Throwable) {
            runCatching { ModemStore.setEnabledPref(app, prevEnabled) }
            runCatching { writeConfig(app, prev, Deadline.after(8_000L)) }
            // «apply» сам выберет on/off по восстановленному enabled в конфиге.
            runCatching { Applier.applyScript(app, APPLY_SCRIPT, Deadline.after(15_000L), "apply") }
            throw IOException(t.message ?: t.javaClass.simpleName, t)
        }
    }

    /** Сохранить настройки текущего модема и применить без перезагрузки ГУ. */
    @Synchronized
    fun saveAndApply(ctx: Context, key: String?, settings: ModemSettings): String {
        val app = ctx.applicationContext
        val s = settings.sanitized()
        val k = key.orEmpty()
        val hadProfile = ModemStore.hasProfile(app, k)
        val prev = ModemStore.load(app, k)
        val dl = Deadline.after(45_000L)
        return try {
            ModemStore.save(app, k, s)
            writeConfig(app, s, dl)
            if (ModemStore.normalizeKey(k).isNotEmpty()) writeProfile(app, k, s, dl)
            // Явное сохранение настроек снимает защитную паузу аварийных загрузок модулей.
            runCatching { Applier.shell(app, "rm -f /data/local/tmp/evodeck/priv/modem.guard", dl) }
            // Выключенная функция — только сохранить параметры, обвязку не запускаем.
            if (!s.enabled) {
                Journal.line("modem: настройки сохранены (выключено)")
                return "сохранено"
            }
            val out = withAdbRetry(app) { Applier.applyScript(app, APPLY_SCRIPT, dl, "restart") }
            Journal.line("modem: настройки сохранены — ${out.trim().lines().lastOrNull().orEmpty()}")
            out
        } catch (t: Throwable) {
            val keyNonEmpty = ModemStore.normalizeKey(k).isNotEmpty()
            if (hadProfile) {
                runCatching { ModemStore.save(app, k, prev) }
                runCatching { writeConfig(app, prev, Deadline.after(8_000L)) }
                if (keyNonEmpty) runCatching { writeProfile(app, k, prev, Deadline.after(8_000L)) }
            } else {
                runCatching { ModemStore.clearProfile(app, k) }
                runCatching { ModemStore.setEnabledPref(app, prev.enabled) }
                runCatching { writeConfig(app, prev, Deadline.after(8_000L)) }
                if (keyNonEmpty) runCatching { removeProfileFile(app, k, Deadline.after(8_000L)) }
            }
            runCatching {
                Applier.applyScript(app, APPLY_SCRIPT, Deadline.after(15_000L), if (prev.enabled) "apply" else "off")
            }
            throw IOException(t.message ?: t.javaClass.simpleName, t)
        }
    }

    @Synchronized
    fun restart(ctx: Context): String {
        val app = ctx.applicationContext
        if (!ModemStore.isEnabled(app)) return "функция выключена"
        val dl = Deadline.after(45_000L)
        val out = withAdbRetry(app) { Applier.applyScript(app, APPLY_SCRIPT, dl, "restart") }
        Journal.line("modem: перезапуск — ${out.trim().lines().lastOrNull().orEmpty()}")
        return out
    }

    /** Последнее успешно прочитанное состояние: временный сбой shell не должен мигать «не найден». */
    @Volatile private var lastState: ModemState? = null

    /** Чтение состояния для UI/индикатора. */
    fun readState(ctx: Context): ModemState {
        val enabled = ModemStore.isEnabled(ctx)
        if (!enabled) {
            val off = ModemState(enabled = false, stage = "disabled")
            lastState = off
            return off
        }
        val raw = try {
            Applier.shell(ctx.applicationContext, STATE_READ, Deadline.after(8_000L))
        } catch (t: Throwable) {
            val prev = lastState ?: ModemState(enabled = true)
            val why = if (isAdbDrop(t)) "нет связи с ADB" else "нет связи с сервисом: ${t.message ?: t.javaClass.simpleName}"
            return prev.copy(enabled = true, error = why)
        }
        if (raw.isBlank()) {
            val prev = lastState
            return (prev ?: ModemState(enabled = true, present = false)).copy(enabled = true, error = "состояние недоступно")
        }
        val st = ModemStateParser.parse(raw).copy(enabled = true)
        lastState = st
        return st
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
                    if (configEnabled(app) != true) {
                        writeConfig(app, ModemSettings(enabled = ModemStore.isEnabled(app)), Deadline.after(15_000L))
                    }
                    Applier.applyScript(app, APPLY_SCRIPT, Deadline.after(45_000L), "apply")
                }
            } catch (t: Throwable) {
                Journal.err("modem: хранитель", t)
            } finally {
                ensuring.set(false)
            }
        }, "evodeck-modem-ensure").apply { isDaemon = true }.start()
    }

    private val smsLock = Any()

    /** Список входящих SMS (AT-порт или HiLink Web API — выбирает скрипт). */
    fun smsList(ctx: Context): List<ModemSmsMessage> = synchronized(smsLock) {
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
        if (trimmed.startsWith("<")) ModemAtCodec.parseHilinkSms(trimmed)
        else ModemAtCodec.parseSmsList(trimmed)
    }

    /** Отправка SMS. Возвращает краткий ответ модема. */
    fun sendSms(ctx: Context, number: String, text: String): String = synchronized(smsLock) {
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
        "OK"
    }

    /** Отправка USSD и текст ответа оператора. */
    fun sendUssd(ctx: Context, code: String): String = synchronized(smsLock) {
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
        text
    }
}
