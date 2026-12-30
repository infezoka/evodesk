package com.evolute.evodeck.core

import java.util.Locale

/**
 * Чистая логика прогресса OTA (без Android): этапы, форматирование процентов/МБ,
 * троттлинг обновлений UI/уведомления и «без спама» для журнала.
 * Android-часть — [UpdateSession] и [UpdateProgressNotifier]; см. docs/OTA.md.
 */
enum class UpdateStage(val id: String, val title: String, val step: Int) {
    DOWNLOAD("download", "Скачивание", 1),
    VERIFY("verify", "Проверка sha256", 2),
    INSTALL("install", "Установка", 3),
    DONE("done", "Готово", 4),
    ERROR("error", "Ошибка", 4);

    val finished: Boolean get() = this == DONE || this == ERROR

    companion object {
        /** Этапы, которые показываются пользователю цепочкой «Скачивание → Проверка → Установка». */
        val STEPS = listOf(DOWNLOAD, VERIFY, INSTALL)

        fun of(id: String): UpdateStage = values().firstOrNull { it.id == id } ?: DOWNLOAD
    }
}

/** Снимок прогресса обновления. [version] — versionName новой сборки (или «?» до ответа сервера). */
data class UpdateState(
    val version: String,
    val stage: UpdateStage,
    val done: Long = 0L,
    val total: Long = 0L,
    val message: String? = null,
    val source: String = "dashboard"
) {
    /** Процент только для скачивания с известным размером; иначе null (indeterminate). */
    val percent: Int? get() = if (stage == UpdateStage.DOWNLOAD) UpdateProgressFormat.percent(done, total) else null

    val finished: Boolean get() = stage.finished
}

object UpdateProgressFormat {
    private const val MB = 1048576.0

    fun percent(done: Long, total: Long): Int? =
        if (total <= 0L) null else ((done.coerceAtLeast(0L) * 100L) / total).toInt().coerceIn(0, 100)

    fun mb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes.coerceAtLeast(0L) / MB)

    /** «35.1/83.7 МБ» или «35.1 МБ», если размер неизвестен. */
    fun sizeText(done: Long, total: Long): String =
        if (total > 0L) "${mb(done)}/${mb(total)} МБ" else "${mb(done)} МБ"

    /** Короткое описание этапа: «скачивание 42% (35.1/83.7 МБ)», «проверка sha256», … */
    fun line(s: UpdateState): String = when (s.stage) {
        UpdateStage.DOWNLOAD -> {
            val p = s.percent
            if (p != null) "скачивание $p% (${sizeText(s.done, s.total)})"
            else "скачивание (${sizeText(s.done, s.total)})"
        }
        UpdateStage.VERIFY -> "проверка sha256"
        UpdateStage.INSTALL -> "установка"
        UpdateStage.DONE -> "готово" + (s.message?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        UpdateStage.ERROR -> "ошибка: " + (s.message?.takeIf { it.isNotBlank() } ?: "неизвестно")
    }

    /** Строка журнала: «Обновление 1.78: скачивание 42% (35.1/83.7 МБ)». */
    fun journalLine(s: UpdateState): String = "Обновление ${s.version}: ${line(s)}"

    /** Заголовок для диалога/уведомления: «Обновление EvoDeck 1.78». */
    fun title(s: UpdateState): String =
        if (s.version.isBlank() || s.version == "?") "Обновление EvoDeck" else "Обновление EvoDeck ${s.version}"

    /** «Шаг 1 из 3 · Скачивание» — для финальных этапов пусто. */
    fun stepText(stage: UpdateStage): String =
        if (stage.finished) "" else "Шаг ${stage.step} из ${UpdateStage.STEPS.size} · ${stage.title}"
}

/**
 * Троттлинг обновлений UI/уведомления: не чаще [minIntervalMs], но смена этапа,
 * достижение 100% и финал проходят всегда.
 */
class ProgressThrottle(private val minIntervalMs: Long = 300L) {
    private var lastStage: UpdateStage? = null
    private var lastAt = 0L
    private var lastPct: Int? = null

    @Synchronized
    fun shouldEmit(stage: UpdateStage, pct: Int?, nowMs: Long): Boolean {
        val first = lastStage == null
        val force = first || stage != lastStage || stage.finished || (pct == 100 && lastPct != 100)
        if (!force) {
            if (nowMs - lastAt < minIntervalMs) return false
            if (pct != null && pct == lastPct) return false   // процент не сдвинулся — не дёргаем NotificationManager
        }
        lastStage = stage
        lastAt = nowMs
        lastPct = pct
        return true
    }
}

/**
 * Журнал без спама: пишет начало этапа, каждые [stepPct]% скачивания и финал.
 */
class JournalGate(private val stepPct: Int = 10) {
    private var lastStage: UpdateStage? = null
    private var lastBucket = -1

    @Synchronized
    fun shouldLog(stage: UpdateStage, pct: Int?): Boolean {
        if (stage != lastStage) {
            lastStage = stage
            lastBucket = (pct ?: 0) / stepPct
            return true
        }
        if (pct == null) return false
        val b = pct / stepPct
        if (b > lastBucket) {
            lastBucket = b
            return true
        }
        return false
    }
}

/** Разбор заголовка `Content-Range: bytes 100-999/1000`. total = -1 для `bytes *` без общего размера. */
data class ContentRange(val start: Long, val end: Long, val total: Long) {
    companion object {
        private val RE = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""", RegexOption.IGNORE_CASE)

        fun parse(header: String?): ContentRange? {
            val m = RE.matchEntire(header ?: return null) ?: return null
            val start = m.groupValues[1].toLongOrNull() ?: return null
            val end = m.groupValues[2].toLongOrNull() ?: return null
            if (end < start) return null
            val total = m.groupValues[3].let { if (it == "*") -1L else it.toLongOrNull() ?: return null }
            return ContentRange(start, end, total)
        }
    }
}
