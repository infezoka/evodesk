package com.evolute.evodeck.profile

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class DriverProfile(val id: String, val name: String)

/**
 * Профили водителей. У каждого id; раскладки хранятся по этому id.
 * Пока профиль хранит только имя и привязку к раскладкам.
 */
object ProfileStore {

    private const val PREFS = "evodeck_profiles"
    private const val KEY_LIST = "list"
    private const val KEY_ACTIVE = "active"
    private const val ACTIVE_FILE = "profile.active"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Сохранённый список без создания списка по умолчанию; пусто — списка нет/битый. */
    private fun stored(ctx: Context): List<DriverProfile> {
        val raw = prefs(ctx).getString(KEY_LIST, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DriverProfile(o.getString("id"), o.getString("name"))
            }
        }.getOrDefault(emptyList())
    }

    fun list(ctx: Context): List<DriverProfile> {
        val out = stored(ctx)
        if (out.isNotEmpty()) return out
        val def = listOf(DriverProfile(DEFAULT_ID, "Водитель 1"))
        save(ctx, def)
        return def
    }

    /**
     * Записанный активный id: файл (свежий в любом процессе, в отличие от кэша
     * SharedPreferences), затем prefs. Не проверяется на наличие в списке.
     */
    private fun storedActiveId(ctx: Context): String? {
        val fromFile = runCatching {
            File(ctx.filesDir, ACTIVE_FILE).readText().trim()
        }.getOrNull()
        if (!fromFile.isNullOrBlank()) return fromFile
        return prefs(ctx).getString(KEY_ACTIVE, null)?.takeIf { it.isNotBlank() }
    }

    /**
     * Единое правило выбора активного профиля для [active] и [peekActiveId]:
     * записанный id, если он есть в списке; иначе первый профиль списка. Без списка
     * (свежая установка, :cluster до первого запуска UI) — записанный id как есть.
     * Чистая функция, покрыта JVM-тестом.
     */
    internal fun resolveActiveId(ids: List<String>, stored: String?): String? {
        val s = stored?.takeIf { it.isNotBlank() }
        if (ids.isEmpty()) return s
        return s?.takeIf { it in ids } ?: ids.first()
    }

    fun active(ctx: Context): DriverProfile {
        val all = list(ctx)
        val id = resolveActiveId(all.map { it.id }, storedActiveId(ctx))
        return all.firstOrNull { it.id == id } ?: all.first()
    }

    /**
     * Только чтение активного id, без создания списка по умолчанию. Для процесса :cluster.
     * Правило то же, что у [active]: удалённый/неизвестный id не возвращается, если есть список.
     */
    fun peekActiveId(ctx: Context): String? =
        resolveActiveId(stored(ctx).map { it.id }, storedActiveId(ctx))

    fun activate(ctx: Context, id: String) {
        prefs(ctx).edit().putString(KEY_ACTIVE, id).apply()
        runCatching {
            val f = File(ctx.filesDir, ACTIVE_FILE)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(id)
            if (!tmp.renameTo(f)) {
                f.writeText(id)
                tmp.delete()
            }
        }
    }

    fun add(ctx: Context, name: String): DriverProfile {
        val all = list(ctx).toMutableList()
        var id: String
        do {
            id = "p" + java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        } while (all.any { it.id == id })
        val p = DriverProfile(id, name)
        all += p
        save(ctx, all)
        return p
    }

    fun rename(ctx: Context, id: String, name: String) {
        save(ctx, list(ctx).map { if (it.id == id) it.copy(name = name) else it })
    }

    fun delete(ctx: Context, id: String): Boolean {
        val all = list(ctx)
        if (all.size <= 1) return false
        // Активный — по общему правилу (в т.ч. неявный первый без KEY_ACTIVE).
        val current = active(ctx).id
        val left = all.filterNot { it.id == id }
        save(ctx, left)
        // Удалили активный — активируем оставшийся; явный id пишем и когда его не было,
        // чтобы основной процесс и :cluster не разошлись после удаления первого профиля.
        val next = if (current == id) left.first().id else current
        if (current == id || storedActiveId(ctx) == null) activate(ctx, next)
        return true
    }

    const val DEFAULT_ID = "p1"

    private fun save(ctx: Context, list: List<DriverProfile>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
        prefs(ctx).edit().putString(KEY_LIST, arr.toString()).apply()
    }
}
