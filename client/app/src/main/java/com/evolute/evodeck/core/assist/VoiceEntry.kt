package com.evolute.evodeck.core.assist

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Голосовой вход чужого помощника: чем его вызвать, чтобы он начал слушать. Обычный запуск (`MAIN`/`LAUNCHER`) сюда не входит:
 * он открывает приложение и ничего не слушает. Именно так 231 «звала» Навигатор до 27.12.2026: 119 нажатий в журнале, все `MAIN`.
 *
 * Откуда сведения и что из них не проверено на машине — docs/ALICE-WHEEL.md.
 */
object VoiceEntry {
    const val PKG_NAVI = "ru.yandex.yandexnavi"
    /** «Яндекс — с Алисой AI». */
    const val PKG_SEARCHAPP = "com.yandex.searchapp"
    /** «Яндекс Старт», прежний «Яндекс». */
    const val PKG_SEARCHPLUGIN = "ru.yandex.searchplugin"
    /** Отдельное приложение «Алиса AI». */
    const val PKG_ALICE_AI = "com.yandex.aliceapp"

    val ALICE_PACKAGES = listOf(PKG_SEARCHAPP, PKG_SEARCHPLUGIN, PKG_ALICE_AI)

    const val ACTION_VOICE_COMMAND = "android.intent.action.VOICE_COMMAND"
    /**
     * Открыть Навигатор (документированная схема). Голосовой ввод включает нажатие его кнопки
     * `navi_service_open_voice_search`/`guidance_open_voice_search` через AccessibilityService: `ask_alice`
     * на проверенной версии микрофон не запускает.
     */
    const val NAVI_LAUNCH = "yandexnavi://"

    enum class Way(val text: String) {
        NAVI_LINK(NAVI_LAUNCH),
        VOICE_COMMAND("VOICE_COMMAND"),
        ASSIST("ASSIST")
    }

    /** Чем звать [pkg], по порядку. */
    fun ways(pkg: String): List<Way> = when (pkg) {
        PKG_NAVI -> listOf(Way.NAVI_LINK)
        // VOICE_COMMAND у этих двух помощника не открывает.
        PKG_SEARCHAPP, PKG_SEARCHPLUGIN -> listOf(Way.ASSIST)
        // «Начни слушать» раньше, чем «открой помощника».
        else -> listOf(Way.VOICE_COMMAND, Way.ASSIST)
    }

    /** Всегда с пакетом: общий ASSIST на F515 открывает браузер. */
    fun intent(pkg: String, way: Way): Intent = when (way) {
        Way.NAVI_LINK -> Intent(Intent.ACTION_VIEW, Uri.parse(NAVI_LAUNCH)).setPackage(pkg)
        Way.VOICE_COMMAND -> Intent(ACTION_VOICE_COMMAND).setPackage(pkg)
        Way.ASSIST -> Intent(Intent.ACTION_ASSIST).setPackage(pkg)
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** Есть ли у [pkg] экран для [way]. */
    fun accepts(ctx: Context, pkg: String, way: Way): Boolean = runCatching {
        ctx.packageManager.resolveActivity(intent(pkg, way), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY) != null
    }.getOrDefault(false)

    data class Started(val way: Way?, val why: String)

    /** Первый сработавший способ; [start] возвращает null или причину отказа. */
    internal fun first(ways: List<Way>, start: (Way) -> String?): Started {
        val fails = ArrayList<String>()
        for (w in ways) fails += "${w.text}: ${start(w) ?: return Started(w, "")}"
        return Started(null, fails.joinToString("; "))
    }

    fun start(ctx: Context, pkg: String, ways: List<Way>): Started = first(ways) { w ->
        runCatching { ctx.startActivity(intent(pkg, w)) }.fold({ null }, { it.javaClass.simpleName })
    }
}
