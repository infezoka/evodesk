package com.evolute.evodeck.ui.home

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.ui.theme.EvoAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Иконки приложений для карточек и списка «Добавить виджет»:
 * PackageManager.getApplicationIcon → Bitmap [SIZE_PX] px, кэш по пакету.
 *
 * Кэш живёт в процессе: после перезапуска приложения иконки загружаются заново
 * (в IO, не блокируя кадр), поэтому «пропавших» после ребута иконок нет.
 */
internal object AppIcons {
    /** 128 px: запас под карточки до ~120 dp на экране ГУ (160 dpi) и плотнее. */
    private const val SIZE_PX = 128
    private val cache = LruCache<String, ImageBitmap>(64)
    private val labels = LruCache<String, String>(128)

    fun cached(pkg: String): ImageBitmap? = cache.get(pkg)

    fun load(ctx: Context, pkg: String): ImageBitmap? {
        cache.get(pkg)?.let { return it }
        return runCatching {
            val d = ctx.packageManager.getApplicationIcon(pkg)
            Bitmap.createBitmap(SIZE_PX, SIZE_PX, Bitmap.Config.ARGB_8888).also { bmp ->
                d.setBounds(0, 0, SIZE_PX, SIZE_PX)
                d.draw(Canvas(bmp))
            }.asImageBitmap()
        }.getOrNull()?.also { cache.put(pkg, it) }
    }

    fun label(ctx: Context, pkg: String): String {
        labels.get(pkg)?.let { return it }
        val l = runCatching {
            val pm = ctx.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        labels.put(pkg, l)
        return l
    }

    /**
     * Символ-заглушка, если иконки нет: первая буква подписи, затем пакета,
     * и только в крайнем случае — «▦». Пустой рамки не бывает.
     */
    fun glyph(ctx: Context, pkg: String, fallback: String = ""): String {
        val fromFallback = fallback.trim().firstOrNull()
        if (fromFallback != null) return fromFallback.uppercase()
        val fromLabel = label(ctx, pkg).trim().firstOrNull()
        if (fromLabel != null) return fromLabel.uppercase()
        val fromPkg = pkg.substringAfterLast('.').trim().firstOrNull()
        return (fromPkg ?: '▦').uppercase()
    }
}

/** Иконка пакета; пока грузится или пакета нет — буква [fallback] на подложке. */
@Composable
internal fun AppIcon(pkg: String, size: Dp, fallback: String = "", modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val icon by produceState(AppIcons.cached(pkg), pkg) {
        if (value == null) value = withContext(Dispatchers.IO) { AppIcons.load(ctx, pkg) }
    }
    val shape = RoundedCornerShape(size / 4)
    val img = icon
    if (img != null) {
        Image(bitmap = img, contentDescription = null, modifier = modifier.size(size).clip(shape))
    } else {
        Box(
            modifier = modifier.size(size).clip(shape).background(EvoAccent.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                AppIcons.glyph(ctx, pkg, fallback),
                fontSize = (size.value * 0.45f).sp,
                color = EvoAccent
            )
        }
    }
}
