package com.evolute.evodeck.core

import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Громкость штатных звуков через `car_service` (AudioManager.setStreamVolume на F515
 * не меняет реальные потоки — `mUseFixedVolume=true`, объём задают группы ICarAudio).
 *
 * Уведомления — группа USAGE_NOTIFICATION (`ICarAudio.getVolumeGroupIdForUsage`),
 * 0..100. Предупреждения (поворотники/радар) — Chime Volume через
 * `ICarAudioControl` (index 5, 0..2: низко/средне/высоко). Музыка — группа
 * USAGE_MEDIA (колесо громкости/кнопки руля), 0..100. Все вызовы идут через
 * `EvoAudio` (`evo.dex`) под доменом shell скриптом `evo-audio-apply.sh`.
 */
object VolumeBridge {
    const val SCRIPT = "evo-audio-apply.sh"
    private val notifyCache = AtomicInteger(-1)
    private val chimeCache = AtomicInteger(-1)
    private val mediaCache = AtomicInteger(-1)
    private val mediaPending = AtomicInteger(0)
    private val mediaScheduled = AtomicBoolean(false)
    private val lastStepAt = AtomicLong(0)
    private val lastStepUp = AtomicBoolean(true)
    /** Один поток: нажатия колеса громкости не плодят параллельные root-скрипты. */
    private val mediaExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "evodeck-media-vol").apply { isDaemon = true }
    }

    fun notifyCached(): Int? = notifyCache.get().takeIf { it in 0..100 }

    fun chimeCached(): Int? = chimeCache.get().takeIf { it in 0..2 }

    fun mediaCached(): Int? = mediaCache.get().takeIf { it in 0..100 }

    fun getNotify(ctx: Context): Int? = runCatching {
        val out = Applier.applyScript(ctx, SCRIPT, "notify", "get")
        parseValue(out, "notify")?.also { notifyCache.set(it) }
    }.getOrNull()

    fun setNotify(ctx: Context, level: Int): Int? = runCatching {
        val v = level.coerceIn(0, 100)
        val out = Applier.applyScript(ctx, SCRIPT, "notify", v.toString())
        parseValue(out, "notify")?.also { notifyCache.set(it) }
    }.getOrNull().also { Journal.line("Звук: notify → $level — ${if (it != null) "машина вернула $it" else "не вышло"}") }

    fun getChime(ctx: Context): Int? = runCatching {
        val out = Applier.applyScript(ctx, SCRIPT, "chime", "get")
        parseValue(out, "chime")?.also { chimeCache.set(it) }
    }.getOrNull()

    fun setChime(ctx: Context, level: Int): Int? = runCatching {
        val v = level.coerceIn(0, 2)
        val out = Applier.applyScript(ctx, SCRIPT, "chime", v.toString())
        parseValue(out, "chime")?.also { chimeCache.set(it) }
    }.getOrNull().also { Journal.line("Звук: chime → $level — ${if (it != null) "машина вернула $it" else "не вышло"}") }

    private const val PREFS = "system_sounds"
    private const val ORIGINAL = "original_"

    private val _revision = MutableStateFlow(0)
    /** Растёт после записи из любого места: карточка на главном экране берёт свежее значение из кэша. */
    val revision: StateFlow<Int> = _revision

    /** Всё, что умеет прошивка: только чтение. null в first — причина в second. */
    fun list(ctx: Context): Pair<SystemSounds.Snapshot?, String?> {
        val r = runCatching { Applier.applyScript(ctx, SCRIPT, "list") }
        val text = r.getOrElse { it.message ?: it.javaClass.simpleName }
        val s = SystemSounds.parseList(text)
        s?.errors?.forEach { Journal.line("Звук: $it") }
        return if (s == null || (s.groups.isEmpty() && s.controls.isEmpty())) {
            null to SystemSounds.failure(s?.errors?.joinToString("\n") ?: text)
        } else s to null
    }

    /**
     * Записать системный звук [key] ([SystemSounds.KEYS]) и подтвердить обратным чтением. [before] запоминается
     * при первом изменении — для [restore].
     */
    fun set(ctx: Context, key: String, value: Int, before: Int?): SystemSounds.Written {
        require(key in SystemSounds.KEYS) { key }
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // До записи: если ответ потеряется, вернуть прежнее всё равно будет чем.
        val first = !prefs.contains(ORIGINAL + key) && before != null && before != value
        if (first) prefs.edit().putInt(ORIGINAL + key, before!!).apply()
        val out = runCatching { Applier.applyScript(ctx, SCRIPT, key, value.toString()) }
            .getOrElse { it.message ?: it.javaClass.simpleName }
        val w = SystemSounds.written(out, key, value)
        w.value?.let {
            if (key == "notify") notifyCache.set(it)
            if (key == "chime") chimeCache.set(it)
            _revision.value++
        }
        if (first && w.value == before) prefs.edit().remove(ORIGINAL + key).apply()
        Journal.line("Звук: $key ${before ?: "?"} → $value — ${if (w.ok) "подтверждено" else "не вышло: ${w.error}"}")
        return w
    }

    /** Значения до первого изменения из карточки. */
    fun originals(ctx: Context): Map<String, Int> {
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return SystemSounds.KEYS.filter { prefs.contains(ORIGINAL + it) }.associateWith { prefs.getInt(ORIGINAL + it, 0) }
    }

    /** Вернуть [originals]; вернувшиеся забываются. Возвращает ключи, которые вернуть не вышло. */
    fun restore(ctx: Context): List<String> {
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return originals(ctx).filter { (key, value) ->
            val ok = set(ctx, key, value, null).ok
            if (ok) prefs.edit().remove(ORIGINAL + key).apply()
            !ok
        }.keys.toList()
    }

    fun getMedia(ctx: Context): Int? = runCatching {
        val out = Applier.applyScript(ctx, SCRIPT, "media", "get")
        parseValue(out, "media")?.also { mediaCache.set(it) }
    }.getOrNull()

    /**
     * Громкость музыки +/− (колесо громкости, кнопки руля); не блокирует main.
     * Быстрые нажатия схлопываются в один вызов `EvoAudio media step N`; двойной
     * путь (accessibility + кнопки руля) на одно нажатие гасится окном 40 мс.
     */
    fun mediaStepAsync(ctx: Context, up: Boolean) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        if (now - lastStepAt.get() < 40L && lastStepUp.get() == up) return
        lastStepAt.set(now)
        lastStepUp.set(up)
        mediaPending.addAndGet(if (up) 1 else -1)
        if (mediaScheduled.compareAndSet(false, true)) {
            mediaExec.execute { drainMediaSteps(app) }
        }
    }

    private fun drainMediaSteps(app: Context) {
        while (true) {
            val delta = mediaPending.getAndSet(0)
            if (delta == 0) {
                mediaScheduled.set(false)
                if (mediaPending.get() == 0) return
                if (!mediaScheduled.compareAndSet(false, true)) return
                continue
            }
            val out = runCatching {
                Applier.applyScript(app, SCRIPT, "media", "step", delta.toString())
            }.getOrNull()
            val v = out?.let { parseValue(it, "media") }
            if (v != null) {
                mediaCache.set(v)
            } else {
                repeat(kotlin.math.abs(delta).coerceAtMost(20)) {
                    adjustStreamFallback(app, delta > 0)
                }
            }
        }
    }

    /** Выключить/включить музыку (запоминает прежний уровень в EvoAudio). */
    fun mediaMuteAsync(ctx: Context) {
        val app = ctx.applicationContext
        mediaExec.execute {
            val out = runCatching {
                Applier.applyScript(app, SCRIPT, "media", "mute")
            }.getOrNull()
            val v = out?.let { parseValue(it, "media") }
            if (v != null) mediaCache.set(v) else muteStreamFallback(app)
        }
    }

    /** Если root-скрипт недоступен — хотя бы штатный AudioManager (на F515 может быть no-op). */
    private fun adjustStreamFallback(ctx: Context, up: Boolean) {
        runCatching {
            val am = ctx.getSystemService(AudioManager::class.java) ?: return
            am.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI
            )
        }
    }

    private fun muteStreamFallback(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(AudioManager::class.java) ?: return
            val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
            am.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (muted) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                AudioManager.FLAG_SHOW_UI
            )
        }
    }

    /** `AUDIO_OK chime=1 min=0 max=2` -> 1; `notify=60` -> 60; `media=50` -> 50. */
    internal fun parseValue(out: String, key: String): Int? =
        Regex("$key=(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
}
