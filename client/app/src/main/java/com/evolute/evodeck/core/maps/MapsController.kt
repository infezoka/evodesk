package com.evolute.evodeck.core.maps

import android.content.Context
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.AdbShell

/**
 * Высокоуровневые операции с Яндекс Картами для UI. Держит общий ADB,
 * чтобы DashboardActivity не вызывал adb/adbShell напрямую (правило ARCHITECTURE §2).
 */
object MapsController {

    @Volatile private var shared: AdbShell? = null

    private fun adbShell(ctx: Context): AdbShell =
        shared ?: synchronized(this) {
            shared ?: AdbShell(ctx.applicationContext).also { shared = it }
        }

    private fun adb(ctx: Context, deadline: Deadline = Deadline.NONE) =
        adbShell(ctx).ensureAdb(deadline)

    /**
     * Приводит систему в согласованное состояние: если прошлая попытка оставила
     * пакет EvoDeck в `policy_control`, а тумблер выключен, панели возвращаются
     * ([MapsRuntime.recover]). Ошибка восстановления пишется в журнал.
     */
    fun recover(ctx: Context) {
        runCatching { MapsRuntime.recover(adb(ctx), ctx) }
    }

    fun applyToggle(
        ctx: Context,
        id: String,
        on: Boolean,
        deadline: Deadline = Deadline.NONE
    ): String {
        val adb = adb(ctx, deadline)
        val pkg = MapsRuntime.target(ctx)
        return when (id) {
            "maps_fullscreen" -> MapsRuntime.setFullscreen(adb, ctx, pkg, on)
            "maps_bg_gps" -> MapsRuntime.setBgGps(adb, pkg, on)
            "maps_wifi_scan" -> MapsRuntime.setWifiScan(adb, ctx, on)
            "maps_anim_off" -> MapsRuntime.setAnimations(adb, ctx, on)
            else -> "нет обработчика"
        }
    }

    fun restart(ctx: Context, pkg: String): String =
        MapsRuntime.restart(adb(ctx), pkg)
}
