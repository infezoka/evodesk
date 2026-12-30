package com.evolute.evodeck.core.assist

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.BinderCmd
import com.evolute.evodeck.core.MediaStarter
import com.evolute.evodeck.core.MusicPackages
import com.evolute.evodeck.core.MuteVoiceBridge
import com.evolute.evodeck.core.MuteVoicePlan
import com.evolute.evodeck.core.wheel.WheelVoice

/**
 * Два запуска, общих для кнопок руля и сценариев: штатный помощник и поиск в Яндекс Музыке.
 * Это не «открыть приложение»: у помощника экрана в лаунчере нет, а у музыки нужна вкладка поиска.
 * В машину (CarProperty, адаптер) ничего не пишется.
 */
object AssistLaunch {

    /** Штатный помощник прошивки (Sera). */
    const val ASSISTANT_PACKAGE = "com.huawei.voice.car"

    data class Result(val ok: Boolean, val detail: String)

    // ------------------------------------------------------------------ штатный помощник

    /**
     * Вызвать помощника так же, как это делает его собственная кнопка ([WheelVoice.SERA_CMD]:
     * служба `WAKEUP_RECEIVER`, mode 7). Служба и экран закрыты разрешением signatureOrSystem,
     * поэтому только через root ADB. Работает и когда EvoKeys снял помощника с кнопки 231: снимается
     * маршрут кнопки, служба остаётся. Служба отказала — пробуем экран того же помощника
     * ([SCREEN_CMD]). Другой замены нет: не вышло — причина в ответе, Навигатор или другое
     * приложение вместо помощника не открываем. Блокирующий вызов, не из main.
     */
    fun assistant(ctx: Context): Result {
        missing(ctx)?.let { return it }
        return runCatching { call { Applier.shell(ctx.applicationContext, it) } }
            .map { r -> if (r.ok) r.copy(detail = r.detail + (muted(ctx)?.let { "; $it" } ?: "")) else r }
            .getOrElse { Result(false, "помощник не вызван: нет root ADB (${it.message ?: it.javaClass.simpleName})") }
    }

    /** Помощник слушает и выполняет, но ответа не слышно: он заглушён и не выбран на руле. null — голос есть. */
    fun muted(ctx: Context): String? =
        MUTED.takeIf { runCatching { MuteVoiceBridge.want(ctx) }.getOrNull() == MuteVoicePlan.Want.MUTE }

    const val MUTED = "ответа не будет слышно — включено «Глушить голос штатного ассистента»"

    /** Экран распознавания того же помощника: запасной путь, если его служба не запустилась. */
    val SCREEN_CMD: String = BinderCmd.line(
        "am start -a android.intent.action.VIEW -d hw://vassistant/recognize " +
            "-n $ASSISTANT_PACKAGE/com.huawei.vassistant.carui.MainActivity"
    )

    /** Молчание команды — не отказ: помощник мог запуститься, и второй вызов закрыл бы его. */
    internal fun call(shell: (String) -> String): Result {
        val out = shell(WheelVoice.SERA_CMD)
        val first = parse(out)
        if (first.ok || silent(out)) return first
        return if (parse(shell(SCREEN_CMD)).ok) Result(true, "штатный помощник вызван своим экраном, служба отказала") else first
    }

    private fun silent(out: String): Boolean = out.trim().lowercase().let { it.isEmpty() || it == "killed" || it == "terminated" }

    /** Помощника нет или он отключён — быстрая проверка без ADB; null — можно вызывать. */
    fun missing(ctx: Context): Result? {
        val enabled = runCatching { ctx.packageManager.getApplicationInfo(ASSISTANT_PACKAGE, 0).enabled }.getOrNull()
        return reason(enabled)?.let { Result(false, it) }
    }

    internal fun reason(enabled: Boolean?): String? = when (enabled) {
        null -> "штатный помощник не установлен ($ASSISTANT_PACKAGE)"
        false -> "штатный помощник отключён ($ASSISTANT_PACKAGE)"
        true -> null
    }

    /** Ответ `am startservice`: ошибки он печатает текстом, код возврата при этом бывает 0. */
    internal fun parse(out: String): Result {
        val text = out.trim().replace('\n', ' ')
        val low = text.lowercase()
        return when {
            silent(out) -> Result(false, "помощник не вызван: команда не ответила вовремя")
            "not found" in low -> Result(false, "помощник не вызван: службы нет в этой прошивке")
            "permission" in low || "securityexception" in low -> Result(false, "помощник не вызван: нет прав (${text.take(80)})")
            "error" in low || "exception" in low || "in background" in low -> Result(false, "помощник не вызван: ${text.take(120)}")
            "starting service" in low || "starting: intent" in low -> Result(true, "штатный помощник вызван")
            else -> Result(false, "помощник не вызван: непонятный ответ «${text.take(80)}»")
        }
    }

    // ------------------------------------------------------------------ поиск в Яндекс Музыке

    enum class How { SEARCH, APP }

    data class Step(val pkg: String, val how: How)

    /** Третье имя — на случай другой сборки; на машине стоит Lite. */
    val MUSIC_PACKAGES: List<String> = MusicPackages.YANDEX_FAMILY + "com.yandex.music"

    const val LITE_ACTIVITY = "com.korenskoy.yandexmusic.MainActivity"
    /** Lite сама открывает так вкладки из своего виджета; у поиска маршрут `search` (1.17.4). */
    const val LITE_TAB_EXTRA = "open_tab"
    const val LITE_TAB_SEARCH = "search"

    /** Сначала поиск, потом просто приложение — и только в одном пакете: второй плеер не открываем. */
    internal fun searchPlan(installed: (String) -> Boolean): List<Step> {
        val pkg = MUSIC_PACKAGES.firstOrNull { runCatching { installed(it) }.getOrDefault(false) } ?: return emptyList()
        return How.entries.map { Step(pkg, it) }
    }

    /** Выполнить план: [start] возвращает null при успехе или причину. */
    internal fun runSearch(plan: List<Step>, start: (Step) -> String?): Result {
        if (plan.isEmpty()) return Result(false, "Яндекс Музыка не установлена")
        var why = ""
        for (s in plan) {
            val error = start(s)
            if (error == null) {
                return if (s.how == How.SEARCH) Result(true, "поиск в Яндекс Музыке (${s.pkg})")
                else Result(true, "открыта Яндекс Музыка без поиска — $why")
            }
            why = error
        }
        return Result(false, "Яндекс Музыка не открылась — $why")
    }

    /** Открыть поиск в Яндекс Музыке. Быстро, можно с main. */
    fun musicSearch(ctx: Context): Result {
        val app = ctx.applicationContext
        return runSearch(searchPlan { MediaStarter.isInstalled(app, it) }) { s ->
            val intent = intent(app, s) ?: return@runSearch "нет экрана запуска у ${s.pkg}"
            // Запуск из службы: без NEW_TASK startActivity падает.
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            runCatching { app.startActivity(intent) }.fold({ null }, { "поиск не открылся: ${it.javaClass.simpleName}" })
        }
    }

    private fun intent(ctx: Context, s: Step): Intent? = when {
        s.how == How.APP -> ctx.packageManager.getLaunchIntentForPackage(s.pkg)
        s.pkg == MusicPackages.YANDEX_MUSIC_LITE ->
            Intent(Intent.ACTION_MAIN).setClassName(s.pkg, LITE_ACTIVITY).putExtra(LITE_TAB_EXTRA, LITE_TAB_SEARCH)
        // Полная версия: ссылка на поиск не проверена, поэтому есть шаг APP.
        else -> Intent(Intent.ACTION_VIEW, Uri.parse("yandexmusic://search")).setPackage(s.pkg)
    }
}
