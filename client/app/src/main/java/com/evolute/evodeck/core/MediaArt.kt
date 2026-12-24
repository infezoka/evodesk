package com.evolute.evodeck.core

/**
 * Чистая логика загрузки обложек (JVM-тесты), используется [MediaMonitor].
 */
internal object MediaArt {

    /** Обложка на карточке/приборке не больше этого по меньшей стороне — крупнее не декодируем. */
    const val TARGET_PX = 512

    /** Сколько «не загрузившихся» URI помнить, чтобы не дёргать провайдер на каждый апдейт. */
    const val FAILED_CAPACITY = 32

    /**
     * `BitmapFactory.Options.inSampleSize`: наибольшая степень двойки, при которой
     * обе стороны остаются не меньше [reqPx]. Неизвестный размер — 1.
     */
    fun sampleSize(width: Int, height: Int, reqPx: Int = TARGET_PX): Int {
        if (width <= 0 || height <= 0 || reqPx <= 0) return 1
        var s = 1
        while (width / (s * 2) >= reqPx && height / (s * 2) >= reqPx) s *= 2
        return s
    }

    /** Размер, подставляемый в шаблон Яндекса `…/%%`: квадрат, чуть крупнее карточки. */
    const val YANDEX_SIZE = "400x400"

    /** Сеть: не дольше этого на соединение и чтение (обложка не критична). */
    const val NET_TIMEOUT_MS = 5_000

    /** Не качаем по сети больше этого (защита от «не той» ссылки). */
    const val NET_MAX_BYTES = 4 * 1024 * 1024

    /**
     * Первый непустой URI обложки из кандидатов в порядке приоритета
     * (ALBUM_ART_URI → ART_URI → DISPLAY_ICON_URI), приведённый [normalizeUri].
     */
    fun pickUri(candidates: List<String?>): String? =
        candidates.asSequence().mapNotNull { normalizeUri(it) }.firstOrNull()

    /**
     * Нормализация URI обложки:
     * * пустая строка → null;
     * * шаблон Яндекса `…/%%` → конкретный размер [YANDEX_SIZE];
     * * ссылка без схемы (`avatars.yandex.net/...`, `//host/...`) → `https://`.
     * `content://`, `file://`, `android.resource://` и прочие со схемой — как есть.
     */
    fun normalizeUri(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        val sized = s.replace("%%", YANDEX_SIZE)
        return when {
            sized.startsWith("//") -> "https:$sized"
            SCHEME.containsMatchIn(sized) -> sized
            HOST_PATH.matches(sized) -> "https://$sized"
            else -> sized
        }
    }

    /** Сетевая ли ссылка (http/https): такие грузим сами, не через ContentResolver. */
    fun isRemote(uri: String): Boolean {
        val lower = uri.lowercase()
        return lower.startsWith("http://") || lower.startsWith("https://")
    }

    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
    private val HOST_PATH = Regex("^[a-zA-Z0-9-]+(\\.[a-zA-Z0-9-]+)+/.*")
}

/** Ограниченный LRU-набор ключей (неудачные URI обложек). Потокобезопасен. */
internal class BoundedLruSet(private val capacity: Int) {
    private val map = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > capacity
    }

    @Synchronized
    fun add(key: String) {
        map[key] = true
    }

    @Synchronized
    operator fun contains(key: String): Boolean = map[key] != null

    @Synchronized
    fun size(): Int = map.size
}
