package com.evolute.evodeck.core.cluster.media

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.evolute.evodeck.core.MediaMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Кадр для карточки медиа на приборке: уже готовый к отрисовке (обложка скроплена и
 * отмасштабирована под размер карточки), плюс текст и прогресс.
 */
data class ClusterMediaFrame(
    val hasTrack: Boolean = false,
    val title: String = MediaCardPolicy.NO_TRACK_TITLE,
    val subtitle: String = "",
    val cover: Bitmap? = null,
    val coverAlpha: Float = 1f,
    val progress: Float? = null,
    val playing: Boolean = false
) {
    companion object {
        val EMPTY = ClusterMediaFrame()
    }
}

/**
 * Мост «MediaSession → карточка приборки».
 *
 * Источник — [MediaMonitor] (тот же, что на главном экране: `MediaSessionManager` +
 * разрешение «Доступ к уведомлениям»). Мост живёт в процессе `:cluster`, поэтому
 * поднимает отдельный экземпляр `MediaMonitor`: сессии запрашиваются от имени
 * компонента-слушателя EvoDeck, uid тот же, доступ проверяется у компонента.
 *
 * Что делает мост:
 * 1. при смене трека/обложки — кроп + масштаб в квадрат [setCoverSide] и кэш по
 *    (обложка, размер), чтобы не пересчитывать картинку на каждый тик;
 * 2. на паузе — приглушает обложку и через [MediaCardPolicy.CLEAR_AFTER_PAUSE_MS]
 *    убирает её (см. `MediaCardPolicy` и `PauseClock`: старт на уже paused-сессии
 *    и смена paused-трека A→B начинают отсчёт паузы заново);
 * 3. не эмитит одинаковые кадры: окно не перерисовывается зря.
 *
 * Тик прогресса — [tick] раз в секунду (окружение само решает, вызывать ли его).
 */
object ClusterMediaBridge {

    /** Бюджет кэша обложек: ~30 квадратов 320×320 ARGB_8888. */
    private const val MAX_COVER_BYTES = 12 * 1024 * 1024

    private val coverCache = SizeLruCache<String, Bitmap>(MAX_COVER_BYTES)

    private val _frame = MutableStateFlow(ClusterMediaFrame.EMPTY)
    val frame: StateFlow<ClusterMediaFrame> = _frame.asStateFlow()

    private var scope: CoroutineScope? = null
    private var collectJob: Job? = null
    private var appCtx: Context? = null

    private var last: MediaMonitor.State = MediaMonitor.State()
    private var coverSide: Int = 0
    /** Момент перехода «играло → пауза»; 0 — сейчас играет или пауза уже учтена. */
    private var pausedAt: Long = 0L
    private var wasPlaying: Boolean = false

    /** Поднимает монитор и подписку. Повторный вызов без [stop] — перезапуск подписки. */
    fun start(ctx: Context, coverSidePx: Int) {
        val app = ctx.applicationContext
        appCtx = app
        coverSide = coverSidePx.coerceAtLeast(1)
        if (collectJob == null) {
            val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            scope = s
            MediaMonitor.start(app, MediaMonitor.OWNER_CLUSTER)
            // Мост мог подняться на уже paused-сессии: без этого pausedAt = 0,
            // pausedFor всегда 0, и приглушённая обложка остаётся навсегда.
            resetPause(MediaMonitor.state.value)
            collectJob = s.launch {
                MediaMonitor.state.collect { st ->
                    onState(st)
                }
            }
        } else {
            // Подписка уже есть: сессии мог перезапустить сторож/система.
            MediaMonitor.start(app, MediaMonitor.OWNER_CLUSTER)
        }
        recompute()
    }

    /** Смена целевого размера обложки (переехала карточка/другой размер окна). */
    fun setCoverSide(px: Int) {
        val side = px.coerceAtLeast(1)
        if (side == coverSide) return
        coverSide = side
        recompute()
    }

    /** Тик прогресса/паузы; вызывать не чаще раза в секунду. */
    fun tick() {
        if (collectJob != null) recompute()
    }

    fun stop() {
        collectJob?.cancel()
        collectJob = null
        scope = null
        runCatching { MediaMonitor.stop(MediaMonitor.OWNER_CLUSTER) }
        appCtx = null
        last = MediaMonitor.State()
        pausedAt = 0L
        wasPlaying = false
        coverCache.clear()
        _frame.value = ClusterMediaFrame.EMPTY
    }

    /** Есть ли доступ к уведомлениям: без него сессий не будет (диагностика). */
    fun hasAccess(): Boolean = appCtx?.let { MediaMonitor.hasAccess(it) } ?: false

    private fun onState(st: MediaMonitor.State) {
        val now = SystemClock.elapsedRealtime()
        // Пауза/остановка: запоминаем момент один раз, чтобы «очистка после паузы» считалась от него.
        // Смена трека на паузе (A → B) — новая пауза, иначе обложка B сразу скрылась бы.
        pausedAt = PauseClock.update(
            now = now,
            previous = pausedAt,
            startedPlaying = wasPlaying,
            sameTrack = sameTrack(last, st),
            playing = st.playing
        )
        wasPlaying = st.playing
        last = st
        recompute()
    }

    /** Стартовое состояние: пауза, если она уже есть, отсчитывается от текущего момента. */
    private fun resetPause(st: MediaMonitor.State) {
        val now = SystemClock.elapsedRealtime()
        pausedAt = PauseClock.initial(now, st.playing)
        wasPlaying = st.playing
        last = st
    }

    /** Идентичность трека: «это всё ещё тот же трек?». Метаданные может дать любое приложение. */
    private fun sameTrack(previous: MediaMonitor.State, next: MediaMonitor.State): Boolean =
        previous.packageName == next.packageName &&
            previous.title == next.title &&
            previous.artist == next.artist

    private fun recompute() {
        val st = last
        val now = SystemClock.elapsedRealtime()
        val pausedFor = if (pausedAt > 0L) (now - pausedAt).coerceAtLeast(0L) else 0L
        val snapshot = MediaSnapshot(
            title = st.title,
            artist = st.artist,
            playing = st.playing,
            durationMs = st.durationMs,
            positionMs = st.positionNow(),
            hasArt = st.art != null
        )
        val model = MediaCardPolicy.of(snapshot, pausedFor)
        val cover = if (model.cover == CoverVisibility.HIDDEN) null else scaleCover(st.art)
        val next = ClusterMediaFrame(
            hasTrack = model.hasTrack,
            title = model.title,
            subtitle = model.subtitle,
            cover = cover,
            coverAlpha = model.coverAlpha,
            progress = model.progress,
            playing = st.playing
        )
        if (next != _frame.value) _frame.value = next
    }

    /**
     * Кроп + масштаб под квадрат карточки. Кэш по идентичности обложки: пока сессия
     * отдаёт тот же `Bitmap`, пересчёта нет; новая обложка — новая запись.
     */
    private fun scaleCover(art: Bitmap?): Bitmap? {
        if (art == null || coverSide <= 0) return null
        val key = "${System.identityHashCode(art)}:$coverSide"
        coverCache.get(key)?.let { return it }
        val crop = CoverGeometry.crop(art.width, art.height, coverSide, coverSide) ?: return null
        val scaled = runCatching {
            val cropped = if (crop.width == art.width && crop.height == art.height) {
                art
            } else {
                Bitmap.createBitmap(art, crop.left, crop.top, crop.width, crop.height)
            }
            if (cropped.width == coverSide && cropped.height == coverSide) {
                cropped
            } else {
                Bitmap.createScaledBitmap(cropped, coverSide, coverSide, true)
            }
        }.getOrNull() ?: return null
        coverCache.put(key, scaled, scaled.byteCount)
        return scaled
    }
}
