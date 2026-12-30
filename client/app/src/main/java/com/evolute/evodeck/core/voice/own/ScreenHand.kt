package com.evolute.evodeck.core.voice.own

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.evolute.evodeck.core.navi.NaviAccessibilityService

/** Чистый выбор на чужом экране: какое поле — поиск и та ли надпись. */
object ScreenPick {

    /** Поле ввода, каким его видит Accessibility. */
    data class Field(val id: String?, val hint: String?, val text: String?, val editable: Boolean, val password: Boolean, val usable: Boolean)

    private val ID = Regex("search|query|suggest", RegexOption.IGNORE_CASE)
    private val HINT = Regex("поиск|искать|найти|найд|search|куда|адрес|трек|исполнител", RegexOption.IGNORE_CASE)

    /**
     * Поле поиска: по id, затем по подсказке. Без того и другого (Compose id не отдаёт) — только если поле на экране одно. Первое попавшееся
     * не берём: это бывает строка чата или пароля. -1 — нет.
     */
    fun searchField(fields: List<Field>): Int {
        fun ok(f: Field) = f.editable && !f.password && f.usable
        fields.indexOfFirst { ok(it) && it.id?.substringAfterLast('/')?.contains(ID) == true }.let { if (it >= 0) return it }
        fields.indexOfFirst { ok(it) && (it.hint?.contains(HINT) == true || it.text?.contains(HINT) == true) }.let { if (it >= 0) return it }
        val all = fields.indices.filter { ok(fields[it]) }
        return all.singleOrNull()?.takeIf { fields.none { f -> f.password } } ?: -1
    }

    /** Кнопка «Поиск» Навигатора. Голосовая рядом — не она. */
    fun isSearchButton(id: String?, desc: String?): Boolean {
        val i = id?.substringAfterLast('/')?.lowercase().orEmpty()
        val d = desc?.trim()?.lowercase().orEmpty()
        if ("voice" in i || "alice" in i || "голос" in d || "алис" in d || "voice" in d) return false
        return i.contains("open_search") || i.contains("search_button") || i.contains("control_search") || i.contains("search_line") ||
            d == "поиск" || d == "search"
    }

    /** Основы слов запроса: «Ленина» и «улица Ленина, 25» — одно место; короткие слова не в счёт, числа — в счёт. */
    private fun stems(s: String): List<String> = VoiceClassifier.normalize(s).split(Regex("[^а-яa-z0-9]+"))
        .filter { it.length >= 3 || it.isNotEmpty() && it.all(Char::isDigit) }.map { if (it.length > 5) it.dropLast(2) else it }

    /** Надпись отвечает запросу: все слова запроса, а в длинном запросе — все, кроме одного. */
    fun matches(label: String, query: String): Boolean {
        val want = stems(query)
        if (want.isEmpty()) return VoiceClassifier.normalize(label) == VoiceClassifier.normalize(query) && query.isNotBlank()
        val have = VoiceClassifier.normalize(label)
        val words = have.split(Regex("[^а-яa-z0-9]+"))
        val hit = want.count { w -> words.any { it.startsWith(w) } }
        return hit >= if (want.size >= 4) want.size - 1 else want.size
    }
}

/**
 * Руки на чужом экране через Accessibility: найти, нажать, вписать. Каждый запрос ждёт чужой main до 5 с, поэтому вызывать только из
 * рабочего потока голоса. Каждый шаг сверяет пакет окна: на экране может быть не то приложение.
 */
class ScreenHand(private val pkg: String, private val stop: () -> Boolean) {

    companion object {
        private const val STEP_MS = 250L
        private const val NODES = 600
        private const val DEPTH = 40
        val ready: Boolean get() = NaviAccessibilityService.isConnected
        const val NO_ACCESS = "служба «EvoDeck: камеры Навигатора» в «Специальных возможностях» выключена"
    }

    private fun window(): AccessibilityNodeInfo? = runCatching { NaviAccessibilityService.window(pkg) }.getOrNull()

    /** Повторять [look] на окне приложения, пока не найдётся или не выйдет срок. */
    fun <T : Any> wait(ms: Long, look: (AccessibilityNodeInfo) -> T?): T? {
        val until = SystemClock.elapsedRealtime() + ms
        while (!stop()) {
            window()?.let { w -> runCatching { look(w) }.getOrNull()?.let { return it } }
            if (SystemClock.elapsedRealtime() + STEP_MS >= until) return null
            SystemClock.sleep(STEP_MS)
        }
        return null
    }

    fun shown(ms: Long): Boolean = wait(ms) { true } == true

    /** Узлы окна в порядке экрана. */
    fun nodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > DEPTH || out.size >= NODES || !n.isVisibleToUser) return
            out += n
            for (i in 0 until n.childCount) walk(runCatching { n.getChild(i) }.getOrNull() ?: continue, depth + 1)
        }
        walk(root, 0)
        return out
    }

    fun label(n: AccessibilityNodeInfo): String = listOfNotNull(n.text, n.contentDescription).joinToString(" ").trim()

    /** Нажать сам узел или ближайшего кликабельного родителя: надпись в строке списка своего клика не имеет. */
    fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        repeat(6) {
            val now = n ?: return false
            if (now.packageName?.toString() != pkg) return false
            if (now.isClickable && now.isEnabled && now.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = runCatching { now.parent }.getOrNull()
        }
        return false
    }

    /** Вписать [text] в поле поиска и нажать «найти». true — поле показывает этот текст. */
    fun search(text: String, ms: Long): Boolean = wait(ms) { root ->
        val all = nodes(root)
        val at = ScreenPick.searchField(all.map { n ->
            val editable = n.isEditable || n.className?.toString()?.contains("EditText") == true
            ScreenPick.Field(n.viewIdResourceName, n.hintText?.toString(), n.text?.toString(), editable, n.isPassword, n.isEnabled)
        })
        val f = all.getOrNull(at) ?: return@wait null
        if (!f.isFocused) f.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        if (!f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return@wait null
        SystemClock.sleep(STEP_MS)
        f.refresh()
        if (f.text?.toString()?.trim()?.equals(text, ignoreCase = true) != true) return@wait null
        if (Build.VERSION.SDK_INT >= 30) f.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        true
    } == true
}
