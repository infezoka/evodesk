package com.evolute.evodeck.ui.cluster

import android.content.Context
import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.layout.WidgetPlacement
import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.layout.ZoneValidator
import com.evolute.evodeck.profile.ProfileStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Виджет приборки: вид, прямоугольник в пикселях дисплея 1280x480.
 * [animated] — двигается ли значок карточки (см. ClusterGlyph); false — тот же вид,
 * но статичный кадр без Choreographer.
 * [enabled] — показывать ли окно на приборке. Отключённый виджет остаётся в раскладке
 * (место, лимит, валидация), поэтому включение обратно не может нарушить зоны.
 * Флаги на геометрию не влияют.
 * [scale] — свой размер виджета (0.5…1.5, по умолчанию 1.0), множитель к общему размеру
 * слоя; хранимый [rect] не меняется, итоговое окно считает [ClusterScale.effective].
 */
data class ClusterWidget(
    val id: String,
    val kind: Kind,
    val rect: Zone,
    val animated: Boolean = defaultAnimated(kind),
    val enabled: Boolean = true,
    val scale: Float = ClusterScale.WIDGET_DEFAULT
) {
    enum class Kind {
        CLOCK, SPEED, POWER, BATTERY, TEMP, VOLTAGE, CLIMATE, RANGE, CONSUMPTION,
        /** Индикатор EvoDeck для тормоза/рекуперации (две задние фары), см. BrakeLampView. */
        BRAKE,
        /** Тахометр: обороты + температура ОЖ + индикатор тормоза. */
        TACHO,
        /** Обороты ДВС (0x2140016c, подтверждены) и температура ОЖ (кандидаты, не подтверждены). */
        RPM, COOLANT,
        /** ДВС/генератор и рекуперация в кВт (для PHEV). */
        ENERGY,
        /** Передача: селектор 0x21400149 + признак R 0x21400448, см. core/GearMapper. */
        GEAR,
        /** Топливо, % + полоса, см. core/RangeSignals. */
        FUEL,
        /** Двери, багажник, капот: вид сверху, см. DoorStatusView и core/DoorSignals. */
        DOORS,
        /** Радар/ограничение Яндекс Навигатора из NaviAccessibilityService (RAM-канал). */
        CAMERA,
        /**
         * Обложка и трек активной медиасессии (Яндекс Музыка и другие).
         */
        MEDIA;

        companion object {
            fun parse(s: String): Kind? = values().firstOrNull { it.name == s }
        }
    }

    fun placement() = WidgetPlacement(id, kind.name, rect)

    companion object {
        /**
         * По умолчанию значки движутся. Исключение — топливо и запас хода: рядом с картой лишнее движение
         * отвлекает, включить можно в редакторе. У скорости и передачи движения нет вовсе.
         */
        fun defaultAnimated(kind: Kind): Boolean = when (kind) {
            Kind.FUEL, Kind.RANGE -> false
            else -> hasMotion(kind)
        }

        /** Есть ли у типа движение (значок или пульсация дверей) — имеет ли смысл «Анимация». */
        fun hasMotion(kind: Kind): Boolean = kind == Kind.DOORS || kind == Kind.TACHO || ClusterGlyph.motionOf(kind) != null

        /** Типы, у которых движение было до [MOTION_VERSION]: их сохранённый флаг — выбор человека. */
        private val MOVED_BEFORE = setOf(
            Kind.CLOCK, Kind.BATTERY, Kind.TEMP, Kind.COOLANT, Kind.RPM, Kind.FUEL, Kind.RANGE, Kind.DOORS
        )

        /** Растёт, когда движение появляется у новых типов. */
        const val MOTION_VERSION = 2

        /**
         * Сохранённый флаг анимации с учётом версии записи. Раньше у мощности, энергии, климата и других движения не
         * было, но `anim: false` всё равно писался, а переключатель был заблокирован: это не выбор, берётся умолчание.
         */
        fun savedAnim(kind: Kind, anim: Boolean?, version: Int): Boolean? =
            if (version < MOTION_VERSION && kind !in MOVED_BEFORE) null else anim

        /**
         * Виджет из сохранённой записи. Отсутствующие флаги (раскладки до версии с флагами):
         * enabled = true, animated — по типу. Чистая функция, покрыта тестом миграции.
         */
        fun restore(
            id: String,
            kind: Kind,
            rect: Zone,
            anim: Boolean?,
            on: Boolean?,
            scale: Float? = null
        ): ClusterWidget =
            ClusterWidget(
                id = id,
                kind = kind,
                rect = rect,
                animated = anim ?: defaultAnimated(kind),
                enabled = on ?: true,
                // Записи без "s" (до 1.82) и мусорные значения → 100%.
                scale = ClusterScale.normalizeWidget(scale ?: ClusterScale.WIDGET_DEFAULT)
            )
    }
}

/**
 * Раскладка приборки по профилю водителя.
 *
 * Хранится в файле `filesDir/cluster_layouts.json` (карта profileId -> массив виджетов),
 * а не в SharedPreferences: слой работает в отдельном процессе `:cluster`, и его кэш
 * prefs не увидел бы запись из основного процесса. Файл перечитывается при каждом load().
 * Каждая раскладка проверяется через [ZoneValidator] (с 1.82 — свободное размещение:
 * экран 1280×480, минимум 80×48, не больше 11; зоны штатной приборки не запрещают).
 * Старые раскладки (строгие зоны B1) этой проверке удовлетворяют и грузятся как есть.
 */
class ClusterLayoutStore(context: Context, profileId: String? = null) {

    private val ctx = context.applicationContext
    /** Явный id профиля (основной процесс передаёт `ProfileStore.active().id`), иначе общее правило. */
    private val pid = profileId ?: ProfileStore.peekActiveId(ctx) ?: ProfileStore.DEFAULT_ID
    private val file = File(ctx.filesDir, FILE_NAME)

    /** Валидная раскладка профиля или безопасные значения по умолчанию. */
    fun load(): List<ClusterWidget> {
        val all = readAll()
        val raw = all.optJSONArray(pid)?.toString() ?: return defaults
        val parsed = decode(raw) ?: return defaults
        if (parsed.isEmpty()) return defaults
        val check = ZoneValidator.validate(LayoutSpec.CLUSTER, parsed.map { it.placement() })
        if (!check.ok) return defaults
        return migrateOnce(all, parsed)
    }

    /**
     * Разовые миграции («двери», «медиа»): в сохранённую до соответствующей версии
     * раскладку виджет добавляется один раз, если его место свободно и раскладка
     * останется валидной. Отметка в `_migrations` не даёт вернуть виджет, если его
     * потом удалили в редакторе.
     */
    private fun migrateOnce(all: JSONObject, parsed: List<ClusterWidget>): List<ClusterWidget> {
        val marks = all.optJSONObject(MIGRATIONS) ?: JSONObject()
        val done = marks.optJSONArray(pid) ?: JSONArray()
        val doneSet = (0 until done.length()).map { done.optString(it) }.toSet()
        val pending = MIGRATIONS_ORDER.filter { it.first !in doneSet }
        if (pending.isEmpty()) return parsed
        var current = parsed
        var changed = false
        for ((mark, step) in pending) {
            step(current)?.let { current = it; changed = true }
            done.put(mark)
        }
        marks.put(pid, done)
        all.put(MIGRATIONS, marks)
        if (changed) all.put(pid, JSONArray(encode(current)))
        writeAll(all)
        return current
    }

    /** Сохраняет только валидную раскладку; возвращает false, если проверка не прошла. */
    fun save(widgets: List<ClusterWidget>): Boolean {
        val check = ZoneValidator.validate(LayoutSpec.CLUSTER, widgets.map { it.placement() })
        if (!check.ok) return false
        val all = readAll()
        all.put(pid, JSONArray(encode(widgets)))
        return writeAll(all)
    }

    fun reset() {
        val all = readAll()
        all.remove(pid)
        writeAll(all)
    }

    /** Удаляет раскладку профиля (при удалении профиля водителя). */
    fun clear() {
        reset()
    }

    private fun readAll(): JSONObject =
        runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    private fun writeAll(obj: JSONObject): Boolean = runCatching {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(obj.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(obj.toString())
            tmp.delete()
        }
        true
    }.getOrDefault(false)

    companion object {
        private const val FILE_NAME = "cluster_layouts.json"
        /** Служебный ключ файла; id профилей с «_» не начинаются. */
        private const val MIGRATIONS = "_migrations"
        private const val MIGRATION_DOORS = "doors-v1"
        private const val MIGRATION_COMPACT = "compact-v1"

        /** Миграции в порядке применения: отметка → шаг (null — нечего/некуда добавлять). */
        private val MIGRATIONS_ORDER: List<Pair<String, (List<ClusterWidget>) -> List<ClusterWidget>?>> = listOf(
            MIGRATION_DOORS to { w: List<ClusterWidget> -> withDoors(w) },
            MIGRATION_COMPACT to { w: List<ClusterWidget> -> compactDefaults(w) }
        )

        /** Место дверей в раскладке по умолчанию: справа от тормоза, ниже звонка. */
        val DOORS_RECT = Zone(988, 432, 1230, 480)

        /** Позиция тахометра по умолчанию: правая часть приборки, 352×340. */
        val TACHO_RECT = Zone(880, 70, 1232, 410)

        /**
         * Место обложки трека: нижняя левая разрешённая зона `0…520 × 390…480`, под картой
         * (карта 88…358 × 96…382 + отступ 16 → верх ≥ 398) и левее резервной шкалы
         * (537 − 16 = 521). 368×80 — горизонтальная карточка (≥ 200×80).
         */
        val MEDIA_RECT = Zone(16, 400, 384, 480)

        /**
         * Раскладка с добавленным виджетом медиа (обложка) или null: медиа уже есть,
         * места нет (пересечение/лимит) или итог не проходит [ZoneValidator]. Чистая функция.
         */
        fun withMedia(widgets: List<ClusterWidget>): List<ClusterWidget>? {
            if (widgets.any { it.kind == ClusterWidget.Kind.MEDIA }) return null
            val id = if (widgets.none { it.id == "media" }) "media" else "media-${widgets.size}"
            if (!isFree(widgets, MEDIA_RECT)) return null
            val out = widgets + ClusterWidget(id, ClusterWidget.Kind.MEDIA, MEDIA_RECT)
            return out.takeIf { ZoneValidator.validate(LayoutSpec.CLUSTER, it.map { w -> w.placement() }).ok }
        }

        /**
         * Свободно ли место для виджета, добавляемого миграцией. Пользователь может ставить
         * виджеты внахлёст (с 1.82), но миграция сама поверх чужого виджета не кладёт.
         */
        private fun isFree(widgets: List<ClusterWidget>, rect: Zone): Boolean =
            widgets.none { it.rect.intersects(rect) }

        /**
         * Раскладка с добавленным виджетом дверей или null: двери уже есть, места нет
         * (пересечение/лимит) или итог не проходит [ZoneValidator]. Чистая функция.
         */
        fun withDoors(widgets: List<ClusterWidget>): List<ClusterWidget>? {
            if (widgets.any { it.kind == ClusterWidget.Kind.DOORS }) return null
            val id = if (widgets.none { it.id == "doors" }) "doors" else "doors-${widgets.size}"
            if (!isFree(widgets, DOORS_RECT)) return null
            val out = widgets + ClusterWidget(id, ClusterWidget.Kind.DOORS, DOORS_RECT)
            return out.takeIf { ZoneValidator.validate(LayoutSpec.CLUSTER, it.map { w -> w.placement() }).ok }
        }

        /** Сериализация раскладки для передачи в процесс :cluster через Intent. */
        fun encode(widgets: List<ClusterWidget>): String {
            val arr = JSONArray()
            widgets.forEach { w ->
                arr.put(
                    JSONObject()
                        .put("id", w.id)
                        .put("kind", w.kind.name)
                        .put("l", w.rect.left)
                        .put("t", w.rect.top)
                        .put("r", w.rect.right)
                        .put("b", w.rect.bottom)
                        // Старые сборки ключи игнорируют; без ключей — enabled=true, анимация по типу.
                        .put("anim", w.animated)
                        .put("mv", ClusterWidget.MOTION_VERSION)
                        .put("on", w.enabled)
                        // Свой размер виджета; старые сборки ключ игнорируют, без ключа — 1.0.
                        .put("s", ClusterScale.storedWidget(w.scale))
                )
            }
            return arr.toString()
        }

        fun decode(raw: String): List<ClusterWidget>? = runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                val kind = ClusterWidget.Kind.parse(o.getString("kind")) ?: return@mapNotNull null
                // Карточка EvoDeck MEDIA убрана: обложку рисует штатная media.listen (хук).
                if (kind == ClusterWidget.Kind.MEDIA) return@mapNotNull null
                ClusterWidget.restore(
                    id = o.getString("id"),
                    kind = kind,
                    rect = Zone(o.getInt("l"), o.getInt("t"), o.getInt("r"), o.getInt("b")),
                    anim = ClusterWidget.savedAnim(kind, if (o.has("anim")) o.optBoolean("anim") else null, o.optInt("mv", 1)),
                    on = if (o.has("on")) o.optBoolean("on") else null,
                    scale = if (o.has("s")) o.optDouble("s", Double.NaN).toFloat() else null
                )
            }
        }.getOrNull()

        /**
         * Безопасные значения по умолчанию: два столбца по бокам от штатной машины, симметрично середине экрана,
         * вне карты, медиа, звонка и резервных зон. Сетка 8 px, карточки 120×88, зазор 8.
         */
        val defaults: List<ClusterWidget> = listOf(
            ClusterWidget("power", ClusterWidget.Kind.POWER, ClusterArrange.LEFT[0]),
            ClusterWidget("battery", ClusterWidget.Kind.BATTERY, ClusterArrange.LEFT[1]),
            ClusterWidget("energy", ClusterWidget.Kind.ENERGY, ClusterArrange.LEFT[2]),
            ClusterWidget("rpm", ClusterWidget.Kind.RPM, ClusterArrange.RIGHT[0]),
            ClusterWidget("doors", ClusterWidget.Kind.DOORS, ClusterArrange.RIGHT[1], animated = true),
            ClusterWidget("brake", ClusterWidget.Kind.BRAKE, ClusterArrange.RIGHT[2])
        )

        /** Старые крупные дефолты (220×90 в центре) → нынешние по бокам от машины. */
        private val OLD_DEFAULT_RECTS: Map<String, Zone> = mapOf(
            "power" to Zone(400, 120, 620, 210),
            "battery" to Zone(400, 218, 620, 308),
            "energy" to Zone(400, 316, 620, 406),
            "rpm" to Zone(630, 120, 850, 210),
            "doors" to Zone(630, 218, 850, 308),
            "brake" to Zone(630, 316, 850, 406)
        )

        /**
         * Миграция компактной раскладки: если сохранённый виджет всё ещё на старом
         * крупном дефолтном месте — переносим на нынешнее (флаги сохраняем).
         * Изменённые пользователем (другая позиция) не трогаем; если новое место уже занято
         * таким виджетом — не переносим ничего. Дефолты 1.80–1.108 (130×58) не мигрируют:
         * они сохранены человеком, новая раскладка — кнопкой «Сброс».
         */
        fun compactDefaults(widgets: List<ClusterWidget>): List<ClusterWidget>? {
            val target = defaults.associate { it.id to it.rect }
            var changed = false
            val out = widgets.map { w ->
                val old = OLD_DEFAULT_RECTS[w.id]
                val neu = target[w.id]
                if (old != null && neu != null && w.rect == old) {
                    changed = true
                    w.copy(rect = neu)
                } else w
            }
            if (!changed) return null
            val moved = out.filterIndexed { i, w -> w.rect != widgets[i].rect }
            val stayed = out.filterIndexed { i, w -> w.rect == widgets[i].rect }
            if (moved.any { m -> stayed.any { it.rect.intersects(m.rect) } }) return null
            return out.takeIf { ZoneValidator.validate(LayoutSpec.CLUSTER, it.map { w -> w.placement() }).ok }
        }
    }
}
