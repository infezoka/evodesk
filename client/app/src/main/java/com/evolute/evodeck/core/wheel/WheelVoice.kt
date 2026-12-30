package com.evolute.evodeck.core.wheel

import android.content.Context
import com.evolute.evodeck.core.BinderCmd
import com.evolute.evodeck.core.MuteVoiceBridge
import com.evolute.evodeck.core.assist.AssistLaunch
import com.evolute.evodeck.core.assist.MicWatch
import com.evolute.evodeck.core.assist.VoiceEntry
import com.evolute.evodeck.core.navi.NaviA11yGuard
import com.evolute.evodeck.core.navi.NaviAccessibilityService
import com.evolute.evodeck.core.voice.own.OwnVoice
import com.evolute.evodeck.core.voice.own.VoiceFlow

/**
 * Получатель голосовой кнопки. Настройка общая с экраном «Машина → Куда голос
 * с руля» (`DashboardActivity.wheelVoiceTargetDialog`), хранится в
 * SharedPreferences `evodeck_wheel`.
 *
 * «Системный» — штатная Sera. На кнопке 231 её вызывает сама машина, EvoDeck не делает ничего.
 * Остальных зовём их голосовым входом ([VoiceEntry]). Входа нет — причина, а не обычный запуск приложения: для него есть отдельное
 * действие «Запустить приложение» (docs/WHEEL-KEYS.md §15).
 */
object WheelVoice {
    const val PREFS = "evodeck_wheel"
    const val KEY_TARGET = "voice_target"
    const val KEY_PACKAGE = "voice_package"

    const val TARGET_SYSTEM = "system"
    const val TARGET_NAVI = "navi"
    const val TARGET_ALICE = "alice"
    /** Голос EvoDeck. Слово в настройках осталось от прежнего моста, чтобы выбор не слетел. */
    const val TARGET_BRIDGE = "bridge"
    const val TARGET_CUSTOM = "custom"
    /** Префикс пакета в [WheelBinding.arg] для голосового действия (например, pkg:com.yandex.aliceapp). */
    const val PKG_PREFIX = "pkg:"

    const val PKG_NAVI = VoiceEntry.PKG_NAVI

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
        /** Строка для журнала: имена классов в релизе переименованы. */
        abstract val text: String

        object Sera : Plan() {
            override val text = "штатная Sera"
        }

        /** Свой микрофон и своё распознавание; Sera не участвует (docs/VOICE-OWN.md). */
        object Bridge : Plan() {
            override val text = "голос EvoDeck (без Sera)"
        }

        /** Приложение и способы вызвать в нём голос, по порядку. */
        data class App(val pkg: String, val ways: List<VoiceEntry.Way>) : Plan() {
            override val text get() = "$pkg через ${ways.joinToString(" или ") { it.text }}"
        }

        data class Missing(val reason: String) : Plan() {
            override val text get() = "вызвать некого: $reason"
        }
    }

    /** Что стоит на машине: установлен ли пакет и какой голосовой вызов он принимает. */
    class Installed(val has: (String) -> Boolean, val accepts: (String, VoiceEntry.Way) -> Boolean)

    fun plan(target: String, customPackage: String, on: Installed): Plan = when (target) {
        TARGET_NAVI -> when {
            !on.has(PKG_NAVI) -> Plan.Missing("Яндекс Навигатор не установлен")
            else -> voice(PKG_NAVI, on) ?: Plan.Missing("Навигатор не открывается для голосового поиска (${VoiceEntry.NAVI_LAUNCH})")
        }
        TARGET_ALICE -> {
            val found = VoiceEntry.ALICE_PACKAGES.filter(on.has)
            found.firstNotNullOfOrNull { voice(it, on) } ?: Plan.Missing(
                if (found.isNotEmpty()) "${found.joinToString()}: установлено, но голосовой вызов не принимает"
                else "приложение Алисы не установлено — нужно «Яндекс — с Алисой AI», «Яндекс Старт» или «Алиса AI»" +
                    if (on.has(PKG_NAVI)) ". Алиса есть в Навигаторе: выберите «Яндекс Навигатор»" else ""
            )
        }
        TARGET_BRIDGE -> Plan.Bridge
        TARGET_CUSTOM -> custom(customPackage.trim(), on)
        else -> Plan.Sera
    }

    private fun voice(pkg: String, on: Installed): Plan? =
        VoiceEntry.ways(pkg).filter { on.accepts(pkg, it) }.takeIf { it.isNotEmpty() }?.let { Plan.App(pkg, it) }

    private fun custom(pkg: String, on: Installed): Plan = when {
        pkg.isEmpty() -> Plan.Missing("приложение не выбрано")
        pkg == AssistLaunch.ASSISTANT_PACKAGE -> Plan.Sera
        !on.has(pkg) -> Plan.Missing("$pkg не установлен")
        else -> voice(pkg, on) ?: Plan.Missing("$pkg не помощник: голосовой вызов не принимает. Просто открыть его — действие «Запустить приложение»")
    }

    /**
     * Цель конкретного назначения (arg) с откатом на общую настройку, если arg пуст.
     * Формат arg: `system` / `navi` / `alice` / `pkg:<package>`.
     */
    fun planFor(arg: String, globalTarget: String, globalPackage: String, on: Installed): Plan {
        val a = arg.trim()
        return when {
            a.isEmpty() -> plan(globalTarget, globalPackage, on)
            a.startsWith(PKG_PREFIX) -> plan(TARGET_CUSTOM, a.removePrefix(PKG_PREFIX), on)
            else -> plan(a, "", on)
        }
    }

    private fun onDevice(ctx: Context) = Installed({ installed(ctx, it) }, { pkg, way -> VoiceEntry.accepts(ctx, pkg, way) })

    /** Почему с этой целью голос не сработает; null — вызвать есть кого. Для экранов выбора. */
    fun problem(ctx: Context, arg: String): String? = when (val p = planFor(arg, target(ctx), customPackage(ctx), onDevice(ctx))) {
        is Plan.Missing -> p.reason
        is Plan.App -> null
        // Назначенный прямо на кнопку — уже «выбранный»: его не глушим.
        Plan.Sera -> AssistLaunch.missing(ctx)?.detail
            ?: if (arg.trim() == TARGET_SYSTEM && MuteVoiceBridge.keepsChosen(ctx)) null else AssistLaunch.muted(ctx)
        Plan.Bridge -> OwnVoice.problem(ctx)
    }

    /** Токен цели для [WheelBinding.arg]: стандартный ассистент или выбранный пакет. */
    fun argForPackage(pkg: String): String = PKG_PREFIX + pkg.trim()

    /** Человеческая подпись цели для UI/журнала. */
    fun targetLabel(ctx: Context, arg: String): String {
        val a = arg.trim()
        return when {
            a.isEmpty() -> "как в настройках EvoDeck"
            a == TARGET_SYSTEM -> "штатный помощник (Sera)"
            a == TARGET_NAVI -> "Алиса в Яндекс Навигаторе"
            a == TARGET_ALICE -> "Алиса"
            a == TARGET_BRIDGE -> "голос EvoDeck"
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
        val plan = planFor(arg, globalTarget, customPackage(ctx), onDevice(ctx))
        val route = route(keyCode, plan, seraSilent)
        WheelLog.add("голос: кнопка $keyCode, получатель $target → ${plan.text}; Sera на кнопку ${if (seraSilent) "не отвечает" else "отвечает сама"}, $route")
        return when (route) {
            Route.STOCK_HANDLES -> Result(true, "штатная Sera (EvoDeck ничего не запускает)" + (AssistLaunch.muted(ctx)?.let { "; $it" } ?: ""))
            Route.BLOCKED -> Result(false, "Sera ещё отвечает на кнопку — второе не запускаю")
            Route.LAUNCH -> when (plan) {
                is Plan.Missing -> Result(false, plan.reason)
                is Plan.App -> launch(ctx, plan)
                Plan.Sera -> startSera(ctx)
                Plan.Bridge -> startOwn(ctx)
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

    /** Второе нажатие отменяет запись. Чего не хватает, голос покажет на экране сам. */
    private fun startOwn(ctx: Context): Result = when (OwnVoice.press(ctx)) {
        VoiceFlow.Press.STARTED -> Result(true, "голос EvoDeck: слушаю")
        VoiceFlow.Press.CANCELLED -> Result(true, "голос EvoDeck: отмена")
    }

    /** Root-команда занимает до 8 с, поэтому в своём потоке; итог или причина — строкой журнала. */
    internal fun callSera(ctx: Context, log: (String) -> Unit) {
        val app = ctx.applicationContext
        Thread({ log("голос: " + AssistLaunch.assistant(app).detail) }, "evodeck-sera").apply { isDaemon = true }.start()
    }

    private fun launch(ctx: Context, plan: Plan.App): Result {
        MicWatch.forget()
        if (plan.pkg == VoiceEntry.PKG_NAVI) return launchNavi(ctx.applicationContext, plan)
        val before = MicWatch.sessions(ctx)
        val s = VoiceEntry.start(ctx, plan.pkg, plan.ways)
        val name = WheelLabels.appLabel(ctx, plan.pkg)
        if (s.way == null) return Result(false, "$name: помощник не вызван — ${s.why}")
        MicWatch.start(ctx, name, before) { WheelLog.add("голос: $it") }
        return Result(true, "$name: голос вызван (${s.way.text})" + if (micDenied(ctx, plan.pkg)) "; у приложения нет доступа к микрофону" else "")
    }

    /**
     * Ссылка Навигатор только открывает; голос включает нажатие его кнопки через Accessibility. Нажатие с руля приходит в main, а чужое
     * окно отвечает иногда секундами, поэтому всё — и проверка «уже на экране» — в потоке службы.
     */
    private fun launchNavi(app: Context, plan: Plan.App): Result {
        val name = WheelLabels.appLabel(app, plan.pkg)
        val open = { VoiceEntry.start(app, plan.pkg, plan.ways).let { if (it.way == null) it.why else null } }
        val asked = NaviAccessibilityService.requestVoiceClick(open, WheelLog::add, { NaviA11yGuard.onPress(app, WheelLog::add) }) { before ->
            MicWatch.start(app, name, before, MicWatch::naviText) { WheelLog.add("голос: $it") }
        }
        if (!asked) {
            open()?.let { return Result(false, "$name: помощник не вызван — $it") }
            NaviA11yGuard.onPress(app, WheelLog::add)
            return Result(false, "Навигатор открыт, но служба доступности EvoDeck не подключена — восстанавливаю; пока нажмите значок голоса на экране")
        }
        return Result(true, "Навигатор: нажимаю голосовой поиск" + if (micDenied(app, plan.pkg)) "; у приложения нет доступа к микрофону" else "")
    }

    private fun micDenied(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.checkPermission(android.Manifest.permission.RECORD_AUDIO, pkg) != android.content.pm.PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun installed(ctx: Context, pkg: String): Boolean =
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)
}
