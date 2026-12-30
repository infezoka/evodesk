package com.evolute.evodeck.ui.wheel

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

/** Приложение для списка выбора: пакет, подпись и иконка (если декодировалась). */
data class WheelAppEntry(
    val packageName: String,
    val label: String,
    val icon: ImageBitmap?
)

/**
 * Список приложений с иконками для экрана «Кнопки руля». Иконки декодируются
 * один раз в [load] и живут в состоянии Compose.
 */
object WheelAppIcons {

    private const val ICON_PX = 96

    fun load(ctx: Context): List<WheelAppEntry> = runCatching {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        pm.queryIntentActivities(intent, 0)
            .asSequence()
            .filter { it.activityInfo.packageName != ctx.packageName }
            .distinctBy { it.activityInfo.packageName }
            .map { info ->
                WheelAppEntry(
                    packageName = info.activityInfo.packageName,
                    label = info.loadLabel(pm).toString(),
                    icon = runCatching { info.loadIcon(pm) }.getOrNull()?.toImageBitmap(ICON_PX)
                )
            }
            .sortedBy { it.label.lowercase() }
            .toList()
    }.getOrDefault(emptyList())

    fun icon(ctx: Context, pkg: String): ImageBitmap? = runCatching {
        ctx.packageManager.getApplicationIcon(pkg).toImageBitmap(ICON_PX)
    }.getOrNull()

    private fun Drawable.toImageBitmap(size: Int): ImageBitmap? = runCatching {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        setBounds(0, 0, size, size)
        draw(canvas)
        bitmap.asImageBitmap()
    }.getOrNull()
}
