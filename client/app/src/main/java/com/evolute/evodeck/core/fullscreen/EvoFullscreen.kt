package com.evolute.evodeck.core.fullscreen

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowInsets
import android.view.WindowInsetsController
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.maps.MapsFullscreen
import com.evolute.evodeck.core.maps.MapsRuntime
import com.evolute.evodeck.ui.home.HomeActivity
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * «Полный экран EvoDeck»: окно EvoDeck занимает весь экран, верхняя/нижняя полосы
 * SeresSystemUI скрыты, системные панели Android (статус/навигация) убраны для пакета
 * EvoDeck через `policy_control immersive.full=com.evolute.evodeck`.
 *
 * Три слоя, каждый независим от остальных:
 * - окна EvoDeck сами просят immersive у Android ([applyWindow]) — штатный способ любого плеера;
 * - `policy_control` — для прошивок, где он ещё действует;
 * - полосы SeresSystemUI (`TopCarSystemBar`/`BottomCarSystemBar`) прячет хук в `com.android.systemui`
 *   ([BarHide]) — только пока на экране EvoDeck ([attach]); ушли в другое приложение — полосы вернулись.
 *
 * Исходный `policy_control` сохраняется в prefs и восстанавливается при выключении.
 */
object EvoFullscreen {
    const val FEATURE_ID = "evodeck_fullscreen"
    private const val PREFS = "evodeck_fullscreen"
    private const val KEY_POLICY = "policy_original"
    private const val KEY_ACTIVE = "active"

    fun isEnabled(ctx: Context): Boolean = runCatching {
        ctx.applicationContext.getSharedPreferences("features", Context.MODE_PRIVATE)
            .getBoolean("f_$FEATURE_ID", false)
    }.getOrDefault(false)

    /** Режим реально включён (метка ставится после успешного enable, снимается в disable). */
    fun isActive(ctx: Context): Boolean = runCatching {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, false)
    }.getOrDefault(false)

    /** Экраны EvoDeck впереди (дисплей ГУ). Трогается только с main thread. */
    private val shown: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap())
    private val immersed: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap())
    private val attached = AtomicBoolean(false)

    /** Экран EvoDeck сейчас впереди. */
    @Volatile
    var visible: Boolean = false
        private set

    /** «Полный экран EvoDeck» прямо сейчас держит полосы скрытыми. */
    fun holdsBars(ctx: Context): Boolean = BarHide.wanted(isActive(ctx), visible, mapsActive = false)

    fun barsWanted(ctx: Context): Boolean =
        BarHide.wanted(isActive(ctx), visible, MapsRuntime.fullscreenActivePackage(ctx) != null)

    /** Следить за экранами EvoDeck. Идемпотентно; звать до `onStart` первого экрана. */
    fun attach(ctx: Context) {
        val app = ctx.applicationContext as? Application ?: return
        if (!attached.compareAndSet(false, true)) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) = onShown(a)
            // Экран, запущенный до attach, onStarted уже пропустил.
            override fun onActivityResumed(a: Activity) = onShown(a)
            override fun onActivityStopped(a: Activity) = onGone(a)
            override fun onActivityDestroyed(a: Activity) = onGone(a)
            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
        })
    }

    @Suppress("DEPRECATION")
    private fun onShown(a: Activity) {
        // Экран приборки — другой дисплей, полосы ГУ его не касаются.
        val main = runCatching { a.windowManager.defaultDisplay.displayId == Display.DEFAULT_DISPLAY }.getOrDefault(true)
        if (!main) return
        shown += a
        runCatching { applyWindow(a) }
        changed(a)
    }

    private fun onGone(a: Activity) {
        shown -= a
        changed(a)
    }

    private fun changed(ctx: Context) {
        val now = shown.isNotEmpty()
        if (now == visible) return
        visible = now
        // Возврат мог не подтвердиться: смена экрана — повод повторить сразу, а не ждать очереди.
        if (isActive(ctx) || BarHide.mayBeHidden) BarHide.request(ctx)
    }

    /**
     * Попросить Android скрыть системные панели для окна EvoDeck. `policy_control` в Android 11 окна
     * приложений больше не трогает, поэтому окно просит само. Панели возвращаем, только если скрывали.
     */
    private fun applyWindow(a: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val on = isActive(a)
        if (!on && a !in immersed) return
        val c = a.window?.insetsController ?: return
        if (on) {
            c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsets.Type.systemBars())
            immersed += a
        } else {
            c.show(WindowInsets.Type.systemBars())
            immersed -= a
        }
    }

    /** Тумблер переключили при открытом экране: переприменить к видимым окнам. */
    private fun refreshWindows() {
        Handler(Looper.getMainLooper()).post { shown.toList().forEach { runCatching { applyWindow(it) } } }
    }

    /**
     * «Исходный» policy_control для отката: без [pkg] и без пакета, который сейчас держит
     * в `immersive.full` другой режим EvoDeck ([managed], например «Полный экран карт»).
     * Иначе выключение одного режима после выключения другого возвращало бы чужой
     * пакет в immersive (откат к значению, где тот уже был).
     */
    fun originalPolicy(current: String, pkg: String, managed: String?): String {
        var v = if (MapsFullscreen.hasFullscreen(current, pkg)) MapsFullscreen.disable(current, pkg, "") else current
        if (!managed.isNullOrBlank() && managed != pkg && MapsFullscreen.fullPackages(v).contains(managed)) {
            v = MapsFullscreen.disable(v, managed, "")
        }
        return v
    }

    /** По одному: «вкл» и «выкл» подряд (тумблер, загрузка, API) не должны перемешать свои шаги. */
    @Synchronized
    fun set(adb: Adb, ctx: Context, on: Boolean): String {
        val app = ctx.applicationContext
        val pkg = app.packageName
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return if (on) enable(adb, app, pkg, prefs) else disable(adb, app, pkg, prefs)
    }

    /**
     * Загрузка ГУ: вернуть то, что было включено. От [set] отличается двумя вещами. EvoDeck на экран не выводим: открывать
     * ли его, решают «Открывать после загрузки» и список автозапуска, а полосы скроются, когда он откроется. Метку при
     * отказе не снимаем: `policy_control` хранит система, окна и полосы работают и без новой записи.
     */
    @Synchronized
    fun restore(adb: Adb, ctx: Context): String? {
        val app = ctx.applicationContext
        // Под замком: пока ждали, тумблер могли выключить.
        if (!isEnabled(app)) return null
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_ACTIVE, true).commit()
        refreshWindows()
        if (visible) BarHide.request(app)
        enablePolicy(adb, app, app.packageName, prefs)
        return "полный экран EvoDeck восстановлен"
    }

    private fun readPolicy(adb: Adb): String =
        MapsFullscreen.value(runCatching { adb.binderShell("settings get global policy_control").output }.getOrDefault(""))

    private fun writePolicy(adb: Adb, value: String) {
        val r = adb.binderShell(MapsFullscreen.writeCommand(value))
        val out = r.output.trim()
        if (r.exitCode != 0 || out.startsWith("Error") || out.contains("Exception")) {
            throw IllegalStateException("policy_control не записан: ${out.take(120)}")
        }
    }

    private fun enable(
        adb: Adb,
        app: Context,
        pkg: String,
        prefs: android.content.SharedPreferences
    ): String {
        // Сначала то, что видно: окно на весь экран и сам EvoDeck впереди. Настройка и хук в SystemUI идут через ADB и
        // занимают секунды; раньше всё это время экран не менялся.
        val was = isActive(app)
        prefs.edit().putBoolean(KEY_ACTIVE, true).commit()
        refreshWindows()
        bringToFront(app)
        try {
            enablePolicy(adb, app, pkg, prefs)
        } catch (t: Throwable) {
            if (!was) {
                prefs.edit().remove(KEY_ACTIVE).remove(KEY_POLICY).commit()
                refreshWindows()
                BarHide.request(app)
            }
            throw t
        }
        // EvoDeck не на экране (загрузка ГУ): скроем, когда откроется, — чужое приложение без полос не оставляем.
        val now = visible
        val bars = now && MapsRuntime.setSystemBars(app, adb, hide = true)
        // Продление срока и повторы при отказе.
        BarHide.request(app, BarHide.RENEW_MS.takeIf { bars } ?: 10_000L)
        // Ушли с EvoDeck, пока скрипт прятал полосы: вернуть сразу, а не через минуту.
        if (bars && !barsWanted(app)) BarHide.request(app)
        val barsText = when {
            bars -> "скрыты"
            !now -> "скроются, когда EvoDeck на экране"
            else -> "не скрыты: ${BarHide.lastError ?: "причина неизвестна"}"
        }
        Journal.line("Полный экран EvoDeck: ВКЛ · полосы $barsText")
        return "полный экран EvoDeck включён" + if (bars) "" else " (полосы $barsText)"
    }

    /** Поднять EvoDeck на весь экран (из дашборда/фона). */
    private fun bringToFront(app: Context) {
        runCatching {
            app.startActivity(
                Intent(app, HomeActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            )
        }
    }

    private fun enablePolicy(
        adb: Adb,
        app: Context,
        pkg: String,
        prefs: android.content.SharedPreferences
    ) {
        val current = readPolicy(adb)
        if (!prefs.contains(KEY_POLICY)) {
            val original = originalPolicy(current, pkg, MapsRuntime.fullscreenActivePackage(app))
            prefs.edit().putString(KEY_POLICY, original).commit()
        }
        runCatching { adb.binderShell(MapsFullscreen.confirmationCommand("confirmed")) }
        val wanted = MapsFullscreen.enable(current, pkg)
        writePolicy(adb, wanted)
        val actual = readPolicy(adb)
        if (!MapsFullscreen.hasFullscreen(actual, pkg)) {
            throw IllegalStateException("прошивка не применила immersive.full (сейчас: ${actual.ifEmpty { "не задан" }})")
        }
        Journal.line("Полный экран EvoDeck: policy_control=${actual.ifEmpty { "не задан" }}")
    }

    private fun disable(
        adb: Adb,
        app: Context,
        pkg: String,
        prefs: android.content.SharedPreferences
    ): String {
        // Метку снимаем до возврата полос: иначе параллельное продление скрыло бы их снова.
        prefs.edit().remove(KEY_ACTIVE).commit()
        // Порядок важен: сначала окна полос (их прятал хук), потом панели окну EvoDeck. Если просить панели, пока полосы
        // ещё сняты, место под них появляется, а показать нечего — остаются чёрные полосы.
        // Полосы прячет и «Полный экран карт» (тот же bar.hide): пока он включён,
        // не возвращаем их — иначе выключение EvoDeck ломало бы полный экран карт.
        val mapsHolds = MapsRuntime.fullscreenActivePackage(app) != null
        val back = !mapsHolds && MapsRuntime.setSystemBars(app, adb, hide = false)
        if (!mapsHolds && !back) BarHide.request(app, 10_000L)
        refreshWindows()
        if (BarsRefreshActivity.needed(visible, mapsHolds)) BarsRefreshActivity.launch(app)

        val current = readPolicy(adb)
        val original = prefs.getString(KEY_POLICY, null)
        val wanted = MapsFullscreen.disable(current, pkg, original)
        writePolicy(adb, wanted)
        val actual = readPolicy(adb)
        val wildcard = MapsFullscreen.fullPackages(actual).contains(MapsFullscreen.WILDCARD)
        if (!wildcard && MapsFullscreen.hasFullscreen(actual, pkg)) {
            throw IllegalStateException("прошивка не сняла immersive.full (сейчас: ${actual.ifEmpty { "не задан" }})")
        }
        prefs.edit().remove(KEY_POLICY).commit()
        Journal.line(
            "Полный экран EvoDeck: ВЫКЛ · policy_control=${actual.ifEmpty { "не задан" }} · " +
                "полосы ${if (mapsHolds) "оставлены скрытыми (полный экран карт)" else if (back) "возвращены" else "не подтверждены: ${BarHide.lastError}"}"
        )
        return "полный экран EvoDeck выключен"
    }
}
