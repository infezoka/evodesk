package com.evolute.evodeck.core.quick

import android.content.Context
import android.net.Uri
import android.provider.Settings
import com.evolute.evodeck.core.AdbAutoEnable
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.PlatformAdapterClient

/**
 * Яркость экрана ГУ.
 *
 * На F515 `Settings.System.SCREEN_BRIGHTNESS` не управляет подсветкой IVI: штатные
 * настройки пишут яркость через `AutoDisplayManager.setLightBrightness(1, 0..100)` →
 * `IPowerManager.setBackLightBrightness(1, …)`. Основной путь — ключ
 * `ID_SETTING_LIGHT_IVI` через [PlatformAdapterClient] (тот же binder, что и у яркости
 * приборки, без ADB и root). `Settings.System` + ADB остаются запасным путём.
 *
 * Автояркость выключается (`screen_brightness_mode=0`), как при движении штатного
 * ползунка: напрямую с `WRITE_SECURE_SETTINGS`; через ADB — только на запасном пути.
 */
object ScreenBrightness {
    private const val NAME = "ГУ"
    internal const val KEY_IVI = "ID_SETTING_LIGHT_IVI"
    /** Включена ли сама подсветка панели. Только чтение: запись погасила бы экран. */
    private const val KEY_IVI_ON = "ID_DISPLAY_SWITCH"
    /** Тот же уровень, но прямо от службы питания, мимо штатных настроек: проверка для двух других. */
    private const val KEY_IVI_DIRECT = "ID_DISPLAY_BRT"
    private val PANEL_KEYS = listOf(KEY_IVI, KEY_IVI_DIRECT, KEY_IVI_ON)
    /** Первое подключение к адаптеру — до 5 с, чтения — доли секунды. */
    private const val PANEL_WAIT_MS = 7_000L
    private const val SETTLE_STEP_MS = 150L
    private const val SETTLE_TRIES = 4

    val uri: Uri get() = Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS)

    /** Процент 0..100; null — прочитать не удалось. Вызывать из IO: binder/ADB. */
    fun read(ctx: Context): Int? = readAdapter(ctx) ?: runCatching {
        Settings.System.getString(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
            ?.let(QuickToggles::parseBrightness)?.let(QuickToggles::toPercent)
    }.getOrNull()

    /** Подсветка панели: уровень 0..100 и включена ли она; null — не прочитано. [raw] — ответы адаптера как есть. */
    data class Panel(val percent: Int?, val on: Boolean?, val raw: String)

    /** Для диагностики, только чтение. Вызывать из IO: binder без своего срока, поэтому ждём не дольше [PANEL_WAIT_MS]. */
    fun panel(ctx: Context): Panel {
        val app = ctx.applicationContext
        return readPanel(PANEL_WAIT_MS) { PlatformAdapterClient.get(app, it) }
    }

    internal fun readPanel(waitMs: Long, get: (String) -> String?): Panel {
        val got = java.util.concurrent.ConcurrentHashMap<String, String>()
        val t = Thread({
            for (k in PANEL_KEYS) runCatching { get(k) }.getOrNull()?.let { got[k] = it }
        }, "evodeck-panel").apply { isDaemon = true; start() }
        try {
            t.join(waitMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val late = t.isAlive
        val p = parsePanel(got[KEY_IVI], got[KEY_IVI_DIRECT], got[KEY_IVI_ON])
        return if (late) p.copy(raw = p.raw + "; срок ${waitMs / 1000} с вышел") else p
    }

    /**
     * Без службы питания адаптер отвечает не ошибкой, а похожим на правду значением (декомпиляция SW2.29):
     * [level], который идёт через штатные настройки, — 0; [direct] и [on], которые он берёт сам, — −1 и «выключена».
     * Поэтому 0 и «выключена» принимаем, только когда [direct] подтвердил, что служба на связи.
     */
    internal fun parsePanel(level: String?, direct: String?, on: String?): Panel {
        val linked = parsePercent(direct)
        val percent = parsePercent(level)?.takeIf { it > 0 } ?: linked
        val switch = when (on?.trim()) {
            "1", "true" -> true
            "0", "false" -> if (linked != null) false else null
            else -> null
        }
        fun show(v: String?) = v?.replace(Regex("\\s+"), " ")?.trim()?.take(40)?.ifEmpty { "пусто" } ?: "нет ответа"
        return Panel(percent, switch, "$KEY_IVI=${show(level)}, $KEY_IVI_DIRECT=${show(direct)}, $KEY_IVI_ON=${show(on)}")
    }

    private fun readRaw(ctx: Context, key: String): String? =
        runCatching { PlatformAdapterClient.get(ctx.applicationContext, key) }.getOrNull()

    internal fun parsePercent(raw: String?): Int? =
        raw?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }

    private fun readAdapter(ctx: Context): Int? = parsePercent(readRaw(ctx, KEY_IVI))

    /** Вызывать из IO: binder и запасной путь ADB. */
    fun apply(ctx: Context, percent: Int): BrightnessWrite {
        val app = ctx.applicationContext
        val target = percent.coerceIn(0, 100)
        // При автояркости система игнорирует ручное значение; по умолчанию у Seres режим авто.
        val auto = isAuto(app)
        val manual = if (!auto) true else disableAutoDirect(app)

        val viaAdapter = writeAdapter(app, target)
        if (viaAdapter != null) {
            if (!manual) Journal.line("яркость ГУ: авто-режим не снят (нет WRITE_SECURE_SETTINGS)")
            Journal.line("яркость ГУ: $target% адаптер, стало ${viaAdapter.percent}%, auto=$auto")
            return viaAdapter
        }

        val direct = AdbAutoEnable.canWrite(app) && runCatching { writeDirect(app, target) }
            .onFailure { Journal.line("яркость ГУ: напрямую не вышло: ${it.message}") }
            .getOrDefault(false)
        if (!direct) {
            val fail = writeAdb(app, target, auto)
            if (fail != null) return BrightnessWrite(read(app), "$NAME: $fail")
        }
        // 1 % — округление 0..255 ↔ 0..100.
        return BrightnessWrite.confirm(NAME, target, read(app), tolerance = 1).also {
            Journal.line("яркость ГУ: $target% ${if (direct) "напрямую" else "ADB"}, стало ${it.percent}%, auto=$auto")
        }
    }

    private fun isAuto(ctx: Context): Boolean = runCatching {
        Settings.System.getInt(
            ctx.contentResolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        )
    }.getOrDefault(Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) ==
        Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC

    private fun disableAutoDirect(ctx: Context): Boolean {
        if (!AdbAutoEnable.canWrite(ctx)) return false
        return runCatching {
            Settings.System.putInt(
                ctx.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
        }.getOrDefault(false)
    }

    /** null — адаптер недоступен/не принял, сработает запасной путь. */
    private fun writeAdapter(ctx: Context, target: Int): BrightnessWrite? {
        val r = runCatching { PlatformAdapterClient.set(ctx, KEY_IVI, target.toString()) }.getOrNull()
            ?: return null
        if (!r.ok) {
            Journal.line("яркость ГУ: адаптер не принял: ${r.note}")
            return null
        }
        val back = settle(target) { readAdapter(ctx) }
            ?: parsePercent(r.actual)
        return BrightnessWrite.confirm(NAME, target, back, tolerance = 1)
    }

    /** Адаптер может отдать старое значение сразу после записи — ждём до ~450 мс. */
    internal fun settle(target: Int, pause: (Long) -> Unit = { Thread.sleep(it) }, read: () -> Int?): Int? {
        var last: Int? = null
        for (i in 0 until SETTLE_TRIES) {
            if (i > 0) runCatching { pause(SETTLE_STEP_MS) }
            last = read() ?: last
            if (last == target) return last
        }
        return last
    }

    private fun writeDirect(ctx: Context, percent: Int): Boolean {
        val cr = ctx.contentResolver
        return Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, QuickToggles.fromPercent(percent))
    }

    /** null — команда прошла. Своя сессия: плитки карточки закрывают общую после каждой команды. */
    private fun writeAdb(ctx: Context, percent: Int, auto: Boolean): String? {
        val shell = AdbShell(ctx)
        return try {
            val adb = shell.ensureAdb()
            if (auto) QuickToggles.setManualBrightness(adb)
            val r = QuickToggles.setBrightness(adb, percent)
            if (r.exitCode == 0) null else r.output.trim().take(80).ifBlank { "код ${r.exitCode}" }
        } catch (t: Throwable) {
            "нет ADB: ${(t.message ?: t.javaClass.simpleName).take(80)}"
        } finally {
            runCatching { shell.close() }
        }
    }
}
