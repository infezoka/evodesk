package com.evolute.evodeck.core.cluster.media

/**
 * LRU-кэш с бюджетом в байтах (а не по числу записей): обложки одного размера, но
 * разного веса (ARGB_8888 против RGB_565, 200×200 против 400×400). Считаем байты,
 * чтобы большой кадр не вытеснял пять маленьких по случайности.
 *
 * Порядок доступа — `LinkedHashMap(accessOrder = true)`: `get` делает запись «свежей».
 * Не потокобезопасен: используется только из главного потока :cluster.
 */
class SizeLruCache<K, V>(private val maxBytes: Int) {

    private data class Entry<V>(val value: V, val bytes: Int)

    private val map = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)

    /** Занято байт по данным вызывающего (Bitmap.byteCount и т.п.). */
    var usedBytes: Int = 0
        private set

    val size: Int get() = map.size

    init {
        require(maxBytes > 0) { "maxBytes must be > 0" }
    }

    fun get(key: K): V? = map[key]?.value

    /**
     * Кладёт значение, вытесняя самые старые записи, пока бюджет не сойдётся.
     * Возвращает вытесненное значение с тем же ключом (владелец может его recycle).
     */
    fun put(key: K, value: V, sizeBytes: Int): V? {
        val bytes = sizeBytes.coerceAtLeast(0)
        val old = map.put(key, Entry(value, bytes))
        if (old != null) usedBytes -= old.bytes
        usedBytes += bytes
        trim()
        return old?.value
    }

    fun clear() {
        map.clear()
        usedBytes = 0
    }

    private fun trim() {
        val it = map.entries.iterator()
        while (usedBytes > maxBytes && it.hasNext()) {
            val e = it.next()
            usedBytes -= e.value.bytes
            it.remove()
        }
        if (usedBytes < 0) usedBytes = 0
    }
}
