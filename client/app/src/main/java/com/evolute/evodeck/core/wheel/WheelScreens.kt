package com.evolute.evodeck.core.wheel

import android.content.Context
import android.content.Intent

/**
 * Экраны EvoDeck, которые можно повесить на кнопку руля. [token] хранится в
 * мапинге (`SCREEN <token>`), [title] показывается в UI и журнале.
 */
enum class WheelScreen(val token: String, val title: String) {
    HOME("home", "Главный экран"),
    CLIMATE("climate", "Климат (штатная панель)"),
    CLUSTER("cluster", "Редактор приборки"),
    FILES("files", "Файлы"),
    DIAGNOSTICS("diagnostics", "Диагностика сигналов"),
    WHEEL("wheel", "Кнопки руля");

    companion object {
        fun byToken(text: String?): WheelScreen? =
            entries.firstOrNull { it.token.equals(text?.trim(), ignoreCase = true) }
    }
}

/**
 * Открытие экранов EvoDeck из сервиса кнопок руля. Все Intent — NEW_TASK,
 * потому что сервис живёт вне Activity.
 */
object WheelScreens {

    /** @return описание выполненного действия для журнала; пустая строка — не удалось. */
    fun open(ctx: Context, screen: WheelScreen): String = runCatching {
        val intent: Intent = when (screen) {
            // Главный экран ищем через лаунчер: имя Activity не фиксируем,
            // чтобы не зависеть от правок ui/home.
            WheelScreen.HOME -> Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setPackage(ctx.packageName)
            WheelScreen.CLIMATE -> Intent("com.seres.intent.action.TOGGLE_PAGE_HVAC_CONTROLS")
                .setPackage("com.seres.hvac")
            WheelScreen.CLUSTER -> Intent(
                ctx, com.evolute.evodeck.ui.cluster.ClusterEditorActivity::class.java
            )
            WheelScreen.FILES -> com.evolute.evodeck.ui.files.FilesActivity.intent(
                ctx, com.evolute.evodeck.ui.files.FilesActivity.MODE_BROWSE
            )
            WheelScreen.DIAGNOSTICS -> Intent(
                ctx, com.evolute.evodeck.ui.diagnostics.SignalLabActivity::class.java
            )
            WheelScreen.WHEEL -> Intent(
                ctx, com.evolute.evodeck.ui.wheel.WheelKeysActivity::class.java
            )
        }
        if (screen == WheelScreen.CLIMATE) {
            ctx.sendBroadcast(intent)
            screen.title
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            screen.title
        }
    }.getOrDefault("")
}
