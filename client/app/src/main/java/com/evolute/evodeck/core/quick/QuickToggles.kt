package com.evolute.evodeck.core.quick

import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.ShellResult

/**
 * Снимок быстрых переключателей. `null` — прочитать состояние не удалось
 * (команда недоступна на этой прошивке или ADB не ответил).
 */
data class State(
    val wifi: Boolean? = null,
    val bt: Boolean? = null,
    val adb: Boolean? = null
)

/**
 * Быстрые системные тумблеры через root-ADB (`AdbShell.ensureAdb()`).
 *
 * Wi-Fi и Bluetooth — штатные `svc`, ADB по TCP — только включение
 * (`setprop persist.adb.tcp.port 5555` и перезапуск `adbd`; выключать нельзя,
 * см. [enableAdb]), яркость — `settings system screen_brightness` (0..255,
 * в интерфейсе 0..100) — запасной путь [ScreenBrightness] (основной — binder-адаптер).
 * Все команды синхронные: вызывать из IO.
 */
object QuickToggles {

    // ---------------------------------------------------------------- состояние

    fun state(adb: Adb): State {
        // cmd wifi status есть не везде; dumpsys — запасной источник. Оба парсера терпимы к формату.
        val wifiCmd = runCatching { adb.binderShell("cmd wifi status").output }.getOrNull()
        val wifi = parseWifi(wifiCmd ?: "")
            ?: runCatching {
                parseWifi(adb.shell("dumpsys wifi | head -n 40").output)
            }.getOrNull()

        val bt = runCatching {
            parseBt(adb.binderShell("settings get global bluetooth_on").output)
        }.getOrNull()

        val adbOn = runCatching {
            parseAdb(
                adb.shell("getprop persist.adb.tcp.port").output,
                adb.shell("getprop init.svc.adbd").output,
                adb.shell("getprop service.adb.tcp.port").output
            )
        }.getOrNull()

        return State(wifi = wifi, bt = bt, adb = adbOn)
    }

    // ---------------------------------------------------------------- команды

    fun setWifi(adb: Adb, on: Boolean): ShellResult =
        binder(adb, "svc wifi ${if (on) "enable" else "disable"}")

    fun setBt(adb: Adb, on: Boolean): ShellResult =
        binder(adb, "svc bluetooth ${if (on) "enable" else "disable"}")

    /**
     * Только ВКЛЮЧЕНИЕ ADB по TCP. Выключать нельзя: все root-функции EvoDeck идут
     * через 127.0.0.1:5555, без TCP-порта после ребута/перезапуска adbd их не вернуть.
     * Перезапуск `adbd` рвёт текущие сессии (в т.ч. `EvoCar serve`), поэтому UI
     * обязан спросить подтверждение. Если `ctl.restart` не поддержан, скрипт сам
     * делает `stop adbd; start adbd` (выполняется на устройстве целиком, даже если
     * сокет EvoDeck уже закрылся).
     */
    fun enableAdb(adb: Adb): ShellResult = shell(adb, ADB_ENABLE_COMMAND)

    const val ADB_ENABLE_COMMAND =
        "setprop persist.adb.tcp.port 5555; " +
            "setprop ctl.restart adbd || { stop adbd; start adbd; }"

    /** Что делать по тапу на плитку ADB. Выключения нет намеренно. */
    enum class AdbTap {
        /** Уже включён: только объяснить, почему выключать нельзя. */
        KEEP_ON,
        /** Выключен: спросить подтверждение и включить. */
        CONFIRM_ENABLE,
        /** Состояние неизвестно: перечитать, adbd не трогать. */
        RELOAD
    }

    fun adbTap(adbOn: Boolean?): AdbTap = when (adbOn) {
        true -> AdbTap.KEEP_ON
        false -> AdbTap.CONFIRM_ENABLE
        null -> AdbTap.RELOAD
    }

    const val ADB_KEEP_ON_TEXT =
        "ADB по TCP нужен EvoDeck для root-функций — выключать нельзя"

    /** [percent] — 0..100 из интерфейса; в систему уходит 0..255. */
    fun setBrightness(adb: Adb, percent: Int): ShellResult =
        binder(adb, "settings put system screen_brightness ${fromPercent(percent)}")

    /** Выключить автояркость: с ней ручное значение не действует. */
    fun setManualBrightness(adb: Adb): ShellResult =
        binder(adb, "settings put system screen_brightness_mode 0")

    private fun shell(adb: Adb, cmd: String): ShellResult = guarded { adb.shell(cmd) }

    private fun binder(adb: Adb, cmd: String): ShellResult = guarded { adb.binderShell(cmd) }

    private inline fun guarded(run: () -> ShellResult): ShellResult = try {
        run()
    } catch (e: Exception) {
        // adbd перезапускается — штатный обрыв соединения, а не падение приложения.
        ShellResult(-1, e.message ?: "соединение ADB прервано")
    }

    // ---------------------------------------------------------------- чистые парсеры

    /** `cmd wifi status`: «Wifi is enabled», `dumpsys wifi`: «Wi-Fi is enabled». */
    fun parseWifi(out: String): Boolean? {
        val m = Regex("(?i)wi-?fi\\s+is\\s+(enabled|disabled)").find(out) ?: return null
        return m.groupValues[1].equals("enabled", ignoreCase = true)
    }

    /** `settings get global bluetooth_on`: 1 — включён, 0 — выключен. */
    fun parseBt(out: String): Boolean? = when (out.trim()) {
        "1" -> true
        "0" -> false
        else -> null
    }

    /**
     * ADB по TCP включён, если задан положительный порт и служба adbd запущена.
     * `-1`/пустой порт — выключено, `init.svc.adbd` вне `running` — тоже недоступно.
     */
    fun parseAdb(port: String, service: String): Boolean = parseAdb(port, service, "")

    /**
     * С учётом `service.adb.tcp.port`: он перекрывает persist (adbd берёт сначала
     * service, потом persist), поэтому достаточно положительного порта в любом из
     * двух свойств и `init.svc.adbd=running`.
     */
    fun parseAdb(persistPort: String, service: String, servicePort: String): Boolean {
        if (!service.trim().equals("running", ignoreCase = true)) return false
        return port(servicePort) > 0 || port(persistPort) > 0
    }

    private fun port(raw: String): Int = raw.trim().toIntOrNull() ?: 0

    /** Значение `screen_brightness`: 0..255, с зажимом в диапазон. */
    fun parseBrightness(out: String): Int? =
        out.trim().toIntOrNull()?.coerceIn(0, 255)

    /** Системные 0..255 → проценты 0..100 (с округлением). */
    fun toPercent(raw: Int): Int = ((raw.coerceIn(0, 255) * 100 + 127) / 255).coerceIn(0, 100)

    /** Проценты 0..100 → системные 0..255. */
    fun fromPercent(percent: Int): Int = (percent.coerceIn(0, 100) * 255 + 50) / 100
}
