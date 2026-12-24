package com.evolute.evodeck.core.wheel

import android.content.Context
import android.content.Intent
import com.evolute.evodeck.core.assist.AssistLaunch
import com.evolute.evodeck.core.BinderCmd

/**
 * Получатель голосовой кнопки. Настройка общая с экраном «Машина → Куда голос
 * с руля» (`DashboardActivity.wheelVoiceTargetDialog`), хранится в
 * SharedPreferences `evodeck_wheel`.
 *
 * «Системный» — штатная Sera. На кнопке 231 её вызывает сама машина, EvoDeck не делает ничего.
 * Порядок для пакета: `ACTION_ASSIST` с package → `VOICE_COMMAND` с package → обычный запуск.
 * Гарантированной «Алисы внутри Навигатора» здесь нет и не обещается (docs/ALICE-WHEEL.md).
 */
object WheelVoice {
    const val PREFS = "evodeck_wheel"
    const val KEY_TARGET = "voice_target"
    const val KEY_PACKAGE = "voice_package"

    const val TARGET_SYSTEM = "system"
    const val TARGET_NAVI = "navi"
    const val TARGET_ALICE = "alice"
    const val TARGET_CUSTOM = "custom"
    /** Префикс пакета в [WheelBinding.arg] для голосового действия (например, pkg:ru.yandex.alice). */
    const val PKG_PREFIX = "pkg:"

    const val ACTION_VOICE_COMMAND = "android.intent.action.VOICE_COMMAND"
    const val PKG_NAVI = "ru.yandex.yandexnavi"
    val ALICE_PACKAGES = listOf(
        "ru.yandex.searchplugin",
        "ru.yandex.alice",
        "ru.yandex.aliceapp"
    )

    fun target(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TARGET, TARGET_SYSTEM) ?: TARGET_SYSTEM

    fun setTarget(ctx: Context, target: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TARGET, target).apply()
    }

    fun customPackage(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PACKAGE, "").orEmpty()

    fun setCustomPackage(ctx: Context, pkg: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PACKAGE, pkg).apply()
    }

    /** Кому отдать голос. Без отката на общий ACTION_ASSIST: на F515 его открывает браузер. */
    sealed class Plan {
        object Sera : Plan()
        data class App(val pkg: String) : Plan()
        data class Missing(val reason: String) : Plan()
    }

    fun plan(target: String, customPackage: String, installed: (String) -> Boolean): Plan = when (target) {
        TARGET_NAVI -> if (installed(PKG_NAVI)) Plan.App(PKG_NAVI) else Plan.Missing("Яндекс Навигатор не установлен")
        TARGET_ALICE -> ALICE_PACKAGES.firstOrNull(installed)?.let { Plan.App(it) }
            ?: Plan.Missing("приложение Алисы не установлено (${ALICE_PACKAGES.joinToString()})")
        TARGET_CUSTOM -> when {
            customPackage.isBlank() -> Plan.Missing("приложение не выбрано")
            installed(customPackage) -> Plan.App(customPackage)
            else -> Plan.Missing("$customPackage не установлен")
        }
        else -> Plan.Sera
    }

    /**
     * Цель конкретного назначения (arg) с откатом на общую настройку, если arg пуст.
     * Формат arg: `system` / `navi` / `alice` / `pkg:<package>`.
     */
    fun planFor(
        arg: String,
        globalTarget: String,
        globalPackage: String,
        installed: (String) -> Boolean
    ): Plan {
        val a = arg.trim()
        if (a.isEmpty()) return plan(globalTarget, globalPackage, installed)
        if (a.startsWith(PKG_PREFIX)) {
            val pkg = a.removePrefix(PKG_PREFIX).trim()
            return when {
                pkg.isEmpty() -> Plan.Missing("приложение не выбрано")
                installed(pkg) -> Plan.App(pkg)
                else -> Plan.Missing("$pkg не установлен")
            }
        }
        return plan(a, "", installed)
    }

    /** Токен цели для [WheelBinding.arg]: стандартный ассистент или выбранный пакет. */
    fun argForPackage(pkg: String): String = PKG_PREFIX + pkg.trim()

    /** Человеческая подпись цели для UI/журнала. */
    fun targetLabel(ctx: Context, arg: String): String {
        val a = arg.trim()
        return when {
            a.isEmpty() -> "как в настройках EvoDeck"
            a == TARGET_SYSTEM -> "штатный помощник (Sera)"
            a == TARGET_NAVI -> "Яндекс.Навигатор"
            a == TARGET_ALICE -> "Алиса"
            a.startsWith(PKG_PREFIX) -> {
                val pkg = a.removePrefix(PKG_PREFIX).trim()
                if (pkg.isEmpty()) "приложение не выбрано" else WheelLabels.appLabel(ctx, pkg)
            }
            else -> a
        }
    }

    /** Подпись текущей общей настройки «Куда голос с руля». */
    fun configuredLabel(ctx: Context): String {
        val t = target(ctx)
        val arg = if (t == TARGET_CUSTOM) argForPackage(customPackage(ctx)) else t
        return targetLabel(ctx, arg)
    }

    /** Является ли назначение штатной Sera (для решения, снимать ли Sera с кнопки 231). */
    fun isStockTarget(arg: String, globalTarget: String): Boolean {
        val t = arg.trim().ifEmpty { globalTarget }
        return t == TARGET_SYSTEM
    }

    /**
     * Кнопка 231 целиком остаётся Sera: на ней только «голос → системный помощник» или ничего. Иначе
     * EvoKeys снимает Sera с кнопки (токен `nosera`), и всё, что назначено, делает EvoDeck.
     */
    fun stockSera(mapping: WheelMapping, target: String): Boolean {
        fun b(g: WheelGesture) = mapping.binding(WheelKeys.KEY_VOICE, g)
        if (!b(WheelGesture.DOUBLE).isNone || !b(WheelGesture.LONG).isNone) return false
        val single = b(WheelGesture.SINGLE)
        return single.isNone ||
            single.action == WheelAction.VOICE && isStockTarget(single.arg, target)
    }

    /** Что делать с голосом, чтобы второй помощник не запустился. */
    enum class Route { LAUNCH, STOCK_HANDLES, BLOCKED }

    /** [seraSilent] — Sera на это нажатие не отвечает (флаг `cap` от EvoKeys). */
    fun route(keyCode: Int, plan: Plan, seraSilent: Boolean): Route = when {
        keyCode != WheelKeys.KEY_VOICE || seraSilent -> Route.LAUNCH
        plan == Plan.Sera -> Route.STOCK_HANDLES
        else -> Route.BLOCKED
    }

    data class Result(val ok: Boolean, val detail: String)

    /** [targetArg] — цель конкретного назначения (WheelBinding.arg); пусто — общая настройка. */
    fun perform(ctx: Context, keyCode: Int, seraSilent: Boolean, targetArg: String = ""): Result {
        val arg = targetArg.trim()
        val globalTarget = target(ctx)
        val target = if (arg.isEmpty()) globalTarget else arg
        val plan = planFor(arg, globalTarget, customPackage(ctx)) { installed(ctx, it) }
        val route = route(keyCode, plan, seraSilent)
        WheelLog.add("голос: кнопка $keyCode, получатель $target → $plan, Sera ${if (seraSilent) "молчит" else "отвечает сама"}, $route")
        return when (route) {
            Route.STOCK_HANDLES -> Result(true, "штатная Sera (EvoDeck ничего не запускает)")
            Route.BLOCKED -> Result(false, "Sera ещё отвечает на кнопку — второе не запускаю")
            Route.LAUNCH -> when (plan) {
                is Plan.Missing -> Result(false, plan.reason)
                is Plan.App -> launchPackage(ctx, plan.pkg)
                Plan.Sera -> startSera(ctx)
            }
        }
    }

    /**
     * То же, что делает Sera по своей кнопке (`WakeupEvent`, mode 7). Служба закрыта разрешением
     * signatureOrSystem, поэтому через root ADB; ответ — в журнал.
     */
    val SERA_CMD: String = BinderCmd.line(
        "am startservice -a com.huawei.ai.wakeup.WAKEUP_RECEIVER -p com.huawei.voice.car " +
            "--es wakeupInfo '{\"direction\":1,\"stage\":1,\"mode\":7,\"needGreetings\":true}' " +
            "--es recognizeText '' --ez isNeedClarify false"
    )

    private fun startSera(ctx: Context): Result {
        AssistLaunch.missing(ctx)?.let { return Result(false, it.detail) }
        callSera(ctx, WheelLog::add)
        return Result(true, "Sera (запрос ушёл)")
    }

    /** Root-команда занимает до 8 с, поэтому в своём потоке; итог или причина — строкой журнала. */
    internal fun callSera(ctx: Context, log: (String) -> Unit) {
        val app = ctx.applicationContext
        Thread({ log("голос: " + AssistLaunch.assistant(app).detail) }, "evodeck-sera").apply { isDaemon = true }.start()
    }

    private fun launchPackage(ctx: Context, pkg: String): Result {
        val tries = listOfNotNull(
            Intent(Intent.ACTION_ASSIST).setPackage(pkg),
            Intent(ACTION_VOICE_COMMAND).setPackage(pkg),
            ctx.packageManager.getLaunchIntentForPackage(pkg)
        )
        for (i in tries) {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = runCatching { i.resolveActivity(ctx.packageManager)?.flattenToShortString() }.getOrNull()
            if (tryStart(ctx, i)) return Result(true, "${i.action?.substringAfterLast('.')} → ${activity ?: pkg}")
        }
        return Result(false, "$pkg не открылся")
    }

    private fun tryStart(ctx: Context, intent: Intent): Boolean = runCatching {
        ctx.startActivity(intent)
        true
    }.getOrDefault(false)

    private fun installed(ctx: Context, pkg: String): Boolean =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
}
