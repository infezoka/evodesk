package com.evolute.evodeck.core.navi

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
 * Состояние дублируется в `filesDir/navi.json`, чтобы слой приборки
 * (`:cluster`, отдельный процесс) мог рисовать карточку. У каждого поля  * timestamp: событие «обновился только знак ограничения» не продлевает жизнь
 * старой камеры. Читатели обязаны брать [State.fresh], иначе протухшая камера
 * переживёт ребут.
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

    /** Запись файла — только из фонового потока; main-thread здесь не блокируется. */
    private val io = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "navi-monitor-io").apply { isDaemon = true }
    }
    @Volatile private var lastWriteAt = 0L
    @Volatile private var lastCameraPresent: Boolean? = null
    @Volatile private var lastEmpty = false
    private val pending = AtomicReference<State?>(null)
    @Volatile private var flushScheduled = false
    /** Поколение очистки: отменяет уже поставленные в очередь записи. */
    @Volatile private var generation = 0L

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
        writeAsync(ctx, _state.value)
    }

    fun clear(ctx: Context) {
        generation++
        _state.value = State()
        lastEmpty = true
        lastCameraPresent = null
        pending.set(null)
        // Удаление идёт в том же однопоточном executor: оно не обгонит уже начатую запись.
        val app = ctx.applicationContext
        io.execute { runCatching { File(app.filesDir, FILE).delete() } }
    }

    /** Атомарная запись, без fsync; не чаще 1 Гц, смена наличия камеры — сразу. */
    private fun writeAsync(ctx: Context, s: State) {
        val app = ctx.applicationContext
        val now = System.currentTimeMillis()
        if (!s.hasAny) {
            if (lastEmpty) return
            lastEmpty = true
            lastCameraPresent = false
            lastWriteAt = now
            pending.set(null)
            val gen = generation
            io.execute { runCatching { writeFile(app, s, gen) } }
            return
        }
        lastEmpty = false
        val cameraPresent = !s.title.isNullOrBlank() || !s.distance.isNullOrBlank()
        val presenceChanged = lastCameraPresent != cameraPresent
        lastCameraPresent = cameraPresent
        if (!presenceChanged && now - lastWriteAt < 1_000L) {
            // Последнее состояние не теряем: дописываем его после окна троттлинга.
            pending.set(s)
            if (!flushScheduled) {
                flushScheduled = true
                val wait = (1_000L - (now - lastWriteAt)).coerceAtLeast(1L)
                io.schedule({
                    flushScheduled = false
                    val p = pending.getAndSet(null)
                    if (p != null) {
                        lastWriteAt = System.currentTimeMillis()
                        val gen = generation
                        runCatching { writeFile(app, p, gen) }
                    }
                }, wait, TimeUnit.MILLISECONDS)
            }
            return
        }
        lastWriteAt = now
        pending.set(null)
        val gen = generation
        io.execute { runCatching { writeFile(app, s, gen) } }
    }

    private fun writeFile(ctx: Context, s: State, gen: Long) {
        if (gen != generation) return
        val f = File(ctx.filesDir, FILE)
        if (!s.hasAny) {
            f.delete()
            return
        }
        val o = JSONObject()
            .put("title", s.title ?: "")
            .put("descr", s.descr ?: "")
            .put("distance", s.distance ?: "")
            .put("limit", s.limit ?: "")
            .put("current", s.current ?: "")
            .put("tsCamera", s.cameraAt)
            .put("tsLimit", s.limitAt)
            .put("tsCurrent", s.currentAt)
            .put("ts", s.updatedAt)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(o.toString())
        // Пока писали, могли вызвать clear() — не воскрешаем файл.
        if (gen != generation) {
            tmp.delete()
            return
        }
        if (!tmp.renameTo(f)) {
            f.writeText(o.toString())
            tmp.delete()
        }
    }

    fun read(ctx: Context): State? = runCatching {
        val f = File(ctx.filesDir, FILE)
        if (!f.exists()) return null
        val o = JSONObject(f.readText())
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
        ).fresh()
    }.getOrNull()
}
