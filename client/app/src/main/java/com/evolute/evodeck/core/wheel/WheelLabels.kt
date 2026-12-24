package com.evolute.evodeck.core.wheel

import android.content.Context

/**
 * Человеческие подписи назначений для экрана и журнала. Иконки приложений
 * грузятся отдельно в UI ([com.evolute.evodeck.ui.wheel.WheelAppIcons]).
 */
object WheelLabels {

    fun describe(ctx: Context, binding: WheelBinding): String = when (binding.action) {
        WheelAction.NONE -> "не назначено"
        WheelAction.APP -> appLabel(ctx, binding.arg)
        WheelAction.SCREEN -> WheelScreen.byToken(binding.arg)?.title
            ?: binding.arg.ifBlank { "экран не выбран" }
        WheelAction.VOICE -> "${binding.action.title}: ${WheelVoice.targetLabel(ctx, binding.arg)}"
        else -> binding.action.title
    }

    /** Название приложения по пакету; неизвестный пакет показываем как есть. */
    fun appLabel(ctx: Context, pkg: String): String {
        val target = pkg.trim()
        if (target.isEmpty()) return "приложение не выбрано"
        return runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(target, 0)).toString()
        }.getOrDefault(target)
    }
}
