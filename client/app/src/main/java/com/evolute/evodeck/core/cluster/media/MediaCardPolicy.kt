package com.evolute.evodeck.core.cluster.media

/**
 * Снимок активной медиасессии в терминах, которые нужны карточке на приборке.
 * Намеренно без `Bitmap`: политику отображения можно проверить на JVM.
 */
data class MediaSnapshot(
    val title: String? = null,
    val artist: String? = null,
    val playing: Boolean = false,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
    val hasArt: Boolean = false
)

/** Что делать с обложкой: показать, приглушить (пауза) или убрать. */
enum class CoverVisibility { FULL, DIM, HIDDEN }

/** Готовая модель карточки: только текст, видимость обложки и прогресс. */
data class MediaCardModel(
    val hasTrack: Boolean,
    val title: String,
    val subtitle: String,
    val cover: CoverVisibility,
    val coverAlpha: Float,
    val progress: Float?
)

/**
 * Правила карточки медиа на приборке.
 *
 * Зачем отдельная политика: приборка — не главный экран. Водитель не должен видеть
 * «залипшую» обложку трека, который уже не играет, и не должен получать скачки картинки
 * на паузе. Поэтому:
 *
 * * играет → обложка полная, прогресс живой;
 * * пауза → обложка приглушена, но видна [CLEAR_AFTER_PAUSE_MS] (вернулся к треку —
 *   узнал его);
 * * пауза дольше → обложка убирается совсем (остаются название/исполнитель);
 * * нет трека или нет обложки → только текст/заглушка, ничего не «достаём» из прошлого.
 *
 * Всё чистое: время передаётся снаружи (`pausedForMs`), поэтому поведение
 * детерминировано и покрыто тестами.
 */
object MediaCardPolicy {

    const val NO_TRACK_TITLE = "Нет медиа"

    /** Сколько пауза держит обложку до полной очистки. */
    const val CLEAR_AFTER_PAUSE_MS = 60_000L

    /** Прозрачность приглушённой обложки на паузе. */
    const val DIM_ALPHA = 0.35f

    /**
     * Ограничения длины: Яндекс.Музыка иногда отдаёт длинные названия с фитами,
     * а метаданные приходят от произвольного приложения — вёрстка не должна «прыгать».
     */
    const val MAX_TITLE_CHARS = 64
    const val MAX_SUBTITLE_CHARS = 48

    /** Нормализует строку метаданных: пробелы/переводы строк → один пробел, обрезка с «…». */
    fun text(raw: String?, maxChars: Int): String {
        val flat = raw.orEmpty().replace(WHITESPACE, " ").trim()
        if (flat.length <= maxChars) return flat
        val cut = flat.take((maxChars - 1).coerceAtLeast(1)).trimEnd()
        return "$cut…"
    }

    fun of(
        snapshot: MediaSnapshot,
        pausedForMs: Long = 0L,
        clearAfterMs: Long = CLEAR_AFTER_PAUSE_MS
    ): MediaCardModel {
        val title = text(snapshot.title, MAX_TITLE_CHARS)
        val hasTrack = title.isNotEmpty()
        val cover = when {
            // Без трека или без картинки — не показываем чужую/прошлую обложку.
            !hasTrack || !snapshot.hasArt -> CoverVisibility.HIDDEN
            snapshot.playing -> CoverVisibility.FULL
            pausedForMs < clearAfterMs.coerceAtLeast(0L) -> CoverVisibility.DIM
            else -> CoverVisibility.HIDDEN
        }
        return MediaCardModel(
            hasTrack = hasTrack,
            title = if (hasTrack) title else NO_TRACK_TITLE,
            subtitle = if (hasTrack) text(snapshot.artist, MAX_SUBTITLE_CHARS) else "",
            cover = cover,
            coverAlpha = if (cover == CoverVisibility.DIM) DIM_ALPHA else 1f,
            progress = if (hasTrack) CoverGeometry.progress(snapshot.positionMs, snapshot.durationMs) else null
        )
    }

    private val WHITESPACE = Regex("\\s+")
}
