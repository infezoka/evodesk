package com.evolute.evodeck.core.navi

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import com.evolute.evodeck.core.RamTextBus
import org.json.JSONObject
import java.io.File

/** Сколько живёт поле без подтверждения от AccessibilityService. */
private const val NAVI_STALE_MS = 10_000L

/**
 * Данные радарных предупреждений Яндекс Навигатора.
 *
 * Источник — `NaviAccessibilityService`: он читает view-id Навигатора
 * (`alertradartitle`, `alertdist`, `alertspeed`, `alertcurspeed` и т.п.).
 * Без root и без
 * инъекций в чужой процесс, но требует включённого AccessibilityService.
 *
 * Состояние передаётся в слой приборки (`:cluster`, отдельный процесс) по
 * RAM-каналу [RamTextBus]; файл `navi.json` не пишется. У каждого поля —
 * timestamp: событие «обновился только знак ограничения» не продлевает жизнь
 * старой камеры. Читатели обязаны брать [State.fresh].
 */
object NaviMonitor {

    data class State(
        val title: String? = null,
        val descr: String? = null,
        val distance: String? = null,
        val limit: String? = null,
        val current: String? = null,
        /** Когда в последний раз приходили поля камеры (title/descr/distance). */
        val cameraAt: Long = 0L,
        /** Когда в последний раз приходил знак ограничения. */
        val limitAt: Long = 0L,
        /** Когда в последний раз приходила текущая скорость. */
        val currentAt: Long = 0L,
        val updatedAt: Long = 0L
    ) {
        fun cameraFresh(now: Long = System.currentTimeMillis()): Boolean = alive(cameraAt, now)

        fun limitFresh(now: Long = System.currentTimeMillis()): Boolean = alive(limitAt, now)

        fun currentFresh(now: Long = System.currentTimeMillis()): Boolean = alive(currentAt, now)

        /**
         * Метка «из будущего» (часы ГУ ушли назад: синхронизация по GPS/сети после старта)
         * — не свежая: иначе камера висела бы на экране и приборке, пока часы не догонят её.
         */
        private fun alive(at: Long, now: Long): Boolean = at > 0L && now - at in 0L..NAVI_STALE_MS

        val hasCamera: Boolean get() = !title.isNullOrBlank() || !distance.isNullOrBlank()
        val hasAny: Boolean get() = hasCamera || !limit.isNullOrBlank() || !current.isNullOrBlank()

        /** Снимок без протухших полей. Вызывать перед отрисовкой. */
        fun fresh(now: Long = System.currentTimeMillis()): State = copy(
            title = title.takeIf { cameraFresh(now) },
            descr = descr.takeIf { cameraFresh(now) },
            distance = distance.takeIf { cameraFresh(now) },
            limit = limit.takeIf { limitFresh(now) },
            current = current.takeIf { currentFresh(now) }
        )
    }

    private const val FILE = "navi.json"

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val bus = RamTextBus("evodeck.navi-live")
    @Volatile private var legacyCleaned = false

    private fun cleanLegacy(ctx: Context) {
        if (legacyCleaned) return
        legacyCleaned = true
        runCatching { File(ctx.applicationContext.filesDir, FILE).delete() }
    }

    @Volatile private var accessAt = 0L
    @Volatile private var accessValue = false

    fun hasAccess(ctx: Context): Boolean {
        val now = System.currentTimeMillis()
        if (now - accessAt < 2_000L) return accessValue
        val v = runCatching {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services")
                ?: return false
            val me = ComponentName(ctx, NaviAccessibilityService::class.java)
            flat.split(':').any { ComponentName.unflattenFromString(it) == me }
        }.getOrDefault(false)
        accessValue = v
        accessAt = now
        return v
    }

    fun update(
        ctx: Context,
        title: String?,
        descr: String?,
        distance: String?,
        limit: String?,
        current: String?
    ) {
        val now = System.currentTimeMillis()
        val old = _state.value
        val cameraSeen = !title.isNullOrBlank() || !descr.isNullOrBlank() || !distance.isNullOrBlank()
        val next = State(
            title = title ?: old.title.takeIf { old.cameraFresh(now) },
            descr = descr ?: old.descr.takeIf { old.cameraFresh(now) },
            distance = distance ?: old.distance.takeIf { old.cameraFresh(now) },
            limit = limit ?: old.limit.takeIf { old.limitFresh(now) },
            current = current ?: old.current.takeIf { old.currentFresh(now) },
            cameraAt = if (cameraSeen) now else old.cameraAt,
            limitAt = if (!limit.isNullOrBlank()) now else old.limitAt,
            currentAt = if (!current.isNullOrBlank()) now else old.currentAt,
            updatedAt = now
        )
        val clean = next.fresh(now)
        _state.value = if (clean.hasAny) clean else State()
        cleanLegacy(ctx)
        bus.publish(if (_state.value.hasAny) encodeState(_state.value) else null)
    }

    fun clear(ctx: Context) {
        _state.value = State()
        bus.publish(null)
        bus.stopServer()
        cleanLegacy(ctx)
    }

    private fun encodeState(s: State): String = JSONObject()
        .put("title", s.title ?: "")
        .put("descr", s.descr ?: "")
        .put("distance", s.distance ?: "")
        .put("limit", s.limit ?: "")
        .put("current", s.current ?: "")
        .put("tsCamera", s.cameraAt)
        .put("tsLimit", s.limitAt)
        .put("tsCurrent", s.currentAt)
        .put("ts", s.updatedAt)
        .toString()

    private fun decodeState(text: String?): State? = runCatching {
        val o = JSONObject(text ?: return null)
        val legacy = o.optLong("ts", 0L)
        State(
            title = o.optString("title").ifBlank { null },
            descr = o.optString("descr").ifBlank { null },
            distance = o.optString("distance").ifBlank { null },
            limit = o.optString("limit").ifBlank { null },
            current = o.optString("current").ifBlank { null },
            cameraAt = o.optLong("tsCamera", legacy),
            limitAt = o.optLong("tsLimit", legacy),
            currentAt = o.optLong("tsCurrent", legacy),
            updatedAt = legacy
        )
    }.getOrNull()

    /** Снимок из RAM-канала для другого процесса (`:cluster`); файл не читается. */
    fun read(ctx: Context): State? = decodeState(bus.latestText(0L))?.fresh()

}
