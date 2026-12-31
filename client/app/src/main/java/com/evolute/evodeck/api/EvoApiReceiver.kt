package com.evolute.evodeck.api

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Context as Ctx
import com.evolute.evodeck.core.CapabilityExecutor
import com.evolute.evodeck.core.cluster.ClusterMode
import com.evolute.evodeck.core.wheel.WheelKeyService
import com.evolute.evodeck.feature.Feature
import com.evolute.evodeck.feature.FeatureCatalog
import com.evolute.evodeck.feature.Kind
import kotlin.concurrent.thread

/** Внешний API принимает только тумблеры; ACTION/SOON через него не выполняем. */
internal fun apiToggleFeature(id: String?): Feature? {
    val f = id?.let { FeatureCatalog.byId(it) } ?: return null
    return f.takeIf { it.kind == Kind.TOGGLE }
}

/**
 * Внешний API EvoDeck для сторонних приложений (широковещательные интенты).
 * Требует разрешение com.evolute.evodeck.permission.CONTROL.
 *
 *   Intent("com.evolute.evodeck.APPLY")
 *     .setPackage("com.evolute.evodeck")
 *     .putExtra("feature", "swipe_close")   // id из каталога
 *     .putExtra("on", true)
 */
class EvoApiReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        android.util.Log.i("EvoApi", "onReceive action=$action")
        // APPLY — включение штатной функции; CLUSTER_MODE — режим приборки «сцена/карта».
        if (action != "com.evolute.evodeck.APPLY" && action != "com.evolute.evodeck.CLUSTER_MODE") return
        val ctx = context.applicationContext
        val prefs = ctx.getSharedPreferences("features", Ctx.MODE_PRIVATE)
        val apiOn = prefs.getBoolean("api_enabled", false)
        val token = prefs.getString("api_token", "") ?: ""
        val tokenOk = token.isNotBlank() && intent.getStringExtra("token") == token
        android.util.Log.i("EvoApi", "apiOn=$apiOn tokenOk=$tokenOk")
        if (!apiOn) return
        if (!tokenOk) return
        if (action == "com.evolute.evodeck.CLUSTER_MODE") {
            val map = intent.getBooleanExtra("map", true)
            val pending = goAsync()
            thread(name = "EvoApiCluster") {
                try {
                    ClusterMode.setMapMode(ctx, map) { ok ->
                        android.util.Log.i("EvoApi", "cluster map=$map ok=$ok")
                        runCatching { pending.finish() }
                    }
                } catch (t: Throwable) {
                    android.util.Log.w("EvoApi", "cluster map=$map failed", t)
                    runCatching { pending.finish() }
                }
            }
            return
        }
        val feature = apiToggleFeature(intent.getStringExtra("feature")) ?: return
        val on = intent.getBooleanExtra("on", true)
        val modeExtra = intent.getStringExtra("mode")
        val pending = goAsync()
        thread(name = "EvoApiApply") {
            val key = "f_${feature.id}"
            val before = if (prefs.contains(key)) prefs.getBoolean(key, false) else null
            try {
                var appliedOn = on
                if (feature.id == com.evolute.evodeck.core.CoverBridge.FEATURE_ID && !modeExtra.isNullOrBlank()) {
                    val mode = com.evolute.evodeck.core.CoverBridge.CoverMode.values()
                        .firstOrNull { it.pref == modeExtra }
                        ?: throw IllegalArgumentException("cover mode: $modeExtra")
                    com.evolute.evodeck.core.CoverBridge.applyMode(ctx, mode, "api")
                    appliedOn = mode != com.evolute.evodeck.core.CoverBridge.CoverMode.STOCK
                    prefs.edit().putBoolean(key, appliedOn).commit()
                } else {
                    // «Выкл» — сначала в prefs: пока идёт скрипт, хранитель по ним же вернул бы функцию обратно.
                    if (!on) prefs.edit().putBoolean(key, false).commit()
                    CapabilityExecutor.apply(ctx, feature, on, source = "api")
                    // API-переключение должно пережить reboot и совпадать с UI.
                    prefs.edit().putBoolean(key, on).commit()
                }
                if (feature.id == "wheel_remap") {
                    if (on) WheelKeyService.start(ctx) else WheelKeyService.stop(ctx)
                }
            } catch (t: Throwable) {
                android.util.Log.w("EvoApi", "apply ${feature.id}=$on failed", t)
                if (!on) prefs.edit().apply { if (before == null) remove(key) else putBoolean(key, before) }.commit()
            } finally {
                runCatching { pending.finish() }
            }
        }
    }
}
