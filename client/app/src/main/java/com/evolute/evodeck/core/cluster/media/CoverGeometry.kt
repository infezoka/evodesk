package com.evolute.evodeck.core.cluster.media

/**
 * Геометрия обложки на приборке: без Android-зависимостей, чтобы считать на JVM-тестах.
 *
 * Обложка из MediaSession приходит произвольного размера (обычно 320…1024 px, не всегда
 * квадрат). В карточке она должна заполнить квадрат без искажений, поэтому берём
 * центральный кроп «по заполнению» (поведение `ContentScale.Crop` в Compose/ImageView).
 */
data class CoverCrop(val left: Int, val top: Int, val width: Int, val height: Int)

object CoverGeometry {

    /**
     * Центральный кроп источника под пропорции цели.
     *
     * Сравнение сторон — целочисленное (`srcW * dstH` против `dstW * srcH`), без float:
     * результат детерминирован и не зависит от округления.
     *
     * null — если любой размер ≤ 0 (сессия может отдать вырожденную обложку).
     */
    fun crop(srcWidth: Int, srcHeight: Int, dstWidth: Int, dstHeight: Int): CoverCrop? {
        if (srcWidth <= 0 || srcHeight <= 0 || dstWidth <= 0 || dstHeight <= 0) return null
        val sourceIsWider = srcWidth.toLong() * dstHeight >= dstWidth.toLong() * srcHeight
        return if (sourceIsWider) {
            // Источник шире цели: режем по бокам, высота остаётся целиком.
            val w = (srcHeight.toLong() * dstWidth / dstHeight).toInt().coerceIn(1, srcWidth)
            CoverCrop((srcWidth - w) / 2, 0, w, srcHeight)
        } else {
            // Источник выше цели: режем сверху и снизу, ширина остаётся целиком.
            val h = (srcWidth.toLong() * dstHeight / dstWidth).toInt().coerceIn(1, srcHeight)
            CoverCrop(0, (srcHeight - h) / 2, srcWidth, h)
        }
    }

    /** Сторона квадрата, вписанного в прямоугольник. */
    fun squareSide(width: Int, height: Int): Int =
        if (width <= 0 || height <= 0) 0 else minOf(width, height)

    /**
     * Доля проигранного трека 0…1 или null, если длительность неизвестна (0/отрицательная).
     * Верхняя граница — 1: позиция из сессии иногда «уезжает» за длительность.
     */
    fun progress(positionMs: Long, durationMs: Long): Float? {
        if (durationMs <= 0L) return null
        val p = positionMs.coerceAtLeast(0L).toDouble() / durationMs.toDouble()
        return p.coerceIn(0.0, 1.0).toFloat()
    }
}
