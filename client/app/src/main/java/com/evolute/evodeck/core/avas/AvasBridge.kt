package com.evolute.evodeck.core.avas

import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.ApplyReply
import com.evolute.evodeck.core.Deadline
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Звук AVAS (Acoustic Vehicle Alerting System, предупреждение пешеходов на тихом ходу).
 *
 * Тумблер `avas_mute` («Отключить звук AVAS»): включён — `EvoAvas set 0`
 * (вендорный HIDL `vendor.ts.automotive.audiocontrol@1.0::IAudioControl.setAvasMode(0)`),
 * выключен — `setAvasMode(1)` (штатный звук). Скрипт `evo-avas-apply.sh`, класс `EvoAvas` в `evo.dex`.
 *
 * Вместе с режимом пишутся ключи Settings.Global. HAL их не читает: из [KEY_ADAPTER_AVAS_MODE] `car_service` берёт режим
 * при своём старте, а запись в них единицы выдаёт, что AVAS включил кто-то ещё. Удержание — [AvasKeeper], docs/AVAS.md.
 */
object AvasBridge {
    const val FEATURE_ID = "avas_mute"
    const val SCRIPT = "evo-avas-apply.sh"
    const val LOG = "avas.log"
    private const val LOG_MAX = 64 * 1024L

    /** Пишет `com.seres.settings` (AutoSoundManager.setAvasMode). */
    internal const val KEY_SOUND_AVAS_MODE = "setting_sound_avas_mode"
    /** Пишет `car_service` (AdapterImpl.setAvasMode) при любом ненулевом режиме. */
    internal const val KEY_ADAPTER_AVAS_MODE = "android.car.ADAPTER/avas_mode"

    /** Ручное переключение и повтор хранителя — строго по очереди: иначе «выкл» перебил бы идущий повтор. */
    private val lock = ReentrantLock()
    /** Ручное действие, пока его не подтвердили prefs (API пишет их последними); null — решают prefs. */
    @Volatile private var manual: Boolean? = null
    @Volatile private var observerRegistered = false
    /** Ссылка нужна: SharedPreferences держит слушателей слабо. */
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("features", Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean =
        runCatching { prefs(ctx).getBoolean("f_$FEATURE_ID", false) }.getOrDefault(false)

    /** Держать AVAS выключенным. */
    fun wanted(ctx: Context): Boolean = AvasPlan.wanted(manual, enabled(ctx))

    /** Чужое включение AVAS увидим по ключам: наблюдатель есть, а в ключах наш 0 (иначе «1 → 1» событием не станет). */
    fun observed(ctx: Context): Boolean = observerRegistered && keysMuted(ctx)

    @Synchronized
    fun watchVendorKeys(ctx: Context) {
        if (observerRegistered) return
        val app = ctx.applicationContext
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            // Свою запись узнаём по значению: мы пишем только 0. Окна «не слушать» нет: в нём терялись чужие записи.
            override fun onChange(selfChange: Boolean, uri: Uri?) = checkKeys(app)
        }
        runCatching {
            val cr = app.contentResolver
            cr.registerContentObserver(Settings.Global.getUriFor(KEY_SOUND_AVAS_MODE), false, observer)
            cr.registerContentObserver(Settings.Global.getUriFor(KEY_ADAPTER_AVAS_MODE), false, observer)
            observerRegistered = true
            // Тумблер сменился — дальше решает он: дашборд после отказа возвращает его сам, без вызова сюда.
            prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, name ->
                if (name == "f_$FEATURE_ID") {
                    manual = null
                    AvasKeeper.poke(if (wanted(app) && !keysMuted(app)) AvasPlan.Trigger.RETRY else AvasPlan.Trigger.TICK)
                }
            }.also { prefs(app).registerOnSharedPreferenceChangeListener(it) }
        }.onFailure { log(app, "наблюдатель ключей не работает: ${it.message ?: it.javaClass.simpleName}") }
    }

    /** Ключи говорят «AVAS включён», а должен быть выключен — разбудить хранителя. */
    internal fun checkKeys(ctx: Context) {
        if (wanted(ctx) && !keysMuted(ctx)) AvasKeeper.poke(AvasPlan.Trigger.VENDOR, keys(ctx))
    }

    private fun key(ctx: Context, name: String): Int? = runCatching {
        Settings.Global.getString(ctx.applicationContext.contentResolver, name)?.toIntOrNull()
    }.getOrNull()

    /** Ни один ключ не требует звука; ключа нет — тоже. */
    internal fun keysMuted(ctx: Context): Boolean =
        (key(ctx, KEY_SOUND_AVAS_MODE) ?: 0) == 0 && (key(ctx, KEY_ADAPTER_AVAS_MODE) ?: 0) == 0

    private fun keys(ctx: Context): String =
        "settings=${key(ctx, KEY_SOUND_AVAS_MODE) ?: "-"},car=${key(ctx, KEY_ADAPTER_AVAS_MODE) ?: "-"}"

    /** on=true → 0 (заглушить), false → 1 (штатный звук). Нет WRITE_SECURE_SETTINGS — в журнал. */
    private fun writeKeys(ctx: Context, on: Boolean) {
        val v = if (on) 0 else 1
        runCatching {
            val cr = ctx.applicationContext.contentResolver
            Settings.Global.putInt(cr, KEY_SOUND_AVAS_MODE, v)
            Settings.Global.putInt(cr, KEY_ADAPTER_AVAS_MODE, v)
        }.onFailure { log(ctx, "ключи не записаны: ${it.message ?: it.javaClass.simpleName}") }
    }

    /** Переключение тумблера. Отказ — исключение: дашборд вернёт тумблер в прежнее положение. */
    fun apply(ctx: Context, on: Boolean): String {
        val app = ctx.applicationContext
        val out = lock.withLock {
            // Сразу: повтор, который ждёт замка, не должен перебить «выкл».
            manual = on
            try {
                writeKeys(app, on)
                ApplyReply.result(SCRIPT, Applier.applyScript(app, SCRIPT, if (on) "on" else "off", "manual"))
            } catch (t: Throwable) {
                // Каким останется тумблер, решит вызвавший: дальше верим только prefs.
                manual = null
                log(app, "manual ${if (on) "on" else "off"} — ошибка: ${t.message ?: t.javaClass.simpleName}")
                AvasKeeper.poke(AvasPlan.Trigger.RETRY)
                throw t
            }
        }
        log(app, "manual ${if (on) "on" else "off"} — ${out.take(120)}")
        AvasKeeper.poke(if (on) AvasPlan.Trigger.MANUAL else AvasPlan.Trigger.TICK)
        return out
    }

    /**
     * Повтор для [AvasKeeper] (фоновый поток): последняя строка скрипта или null, если тумблер уже выключен.
     * [foreign] — AVAS включил кто-то другой: скрипт сначала запишет, чьи это ключи, поэтому свои пишем после него.
     */
    fun reapply(ctx: Context, shell: AdbShell, deadline: Deadline, src: String, foreign: Boolean): String? = lock.withLock {
        val app = ctx.applicationContext
        if (!wanted(app)) return null
        if (!foreign) writeKeys(app, true)
        val out = runCatching {
            shell.apply(deadline, SCRIPT, "on", src).lines().lastOrNull { it.isNotBlank() } ?: "нет ответа"
        }.getOrElse { "error: ${it.message ?: it.javaClass.simpleName}" }
        if (foreign) writeKeys(app, true)
        out
    }

    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    /** `files/avas.log`: события и результаты; уходит с пакетом логов. */
    @Synchronized
    internal fun log(ctx: Context, msg: String) {
        runCatching {
            val f = File(ctx.applicationContext.filesDir, LOG)
            if (f.length() > LOG_MAX) f.writeText(f.readText().takeLast((LOG_MAX / 4).toInt()))
            f.appendText("${stamp.format(Date())} $msg\n")
        }
    }
}
