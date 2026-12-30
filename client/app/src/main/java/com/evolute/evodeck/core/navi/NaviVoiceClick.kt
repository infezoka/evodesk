package com.evolute.evodeck.core.navi

/** Чем кончился ACTION_CLICK. */
internal enum class ClickResult(val text: String) {
    NOT_TRIED("ACTION_CLICK не вызывался"),
    /** Приложение ответило отказом: нажатия не было, повторить можно. */
    REJECTED("ACTION_CLICK → отказ"),
    /** Ответа не дождались. Навигатор мог принять нажатие и выполнить его позже: второе выключило бы микрофон. */
    NO_ANSWER("ACTION_CLICK → нет ответа"),
    DONE("ACTION_CLICK → нажата");

    companion object {
        /** Система ждёт ответа чужого окна 5 с и потом возвращает то же false, что и при отказе; отличаем по времени. */
        const val NO_ANSWER_MS = 4_000L

        fun of(ok: Boolean, tookMs: Long): ClickResult = when {
            ok -> DONE
            tookMs >= NO_ANSWER_MS -> NO_ANSWER
            else -> REJECTED
        }
    }
}

/** Кнопка глазами последней попытки. */
internal data class VoiceNode(
    val id: String, val visible: Boolean, val enabled: Boolean, val clickable: Boolean, val bounds: String,
    val result: ClickResult = ClickResult.NOT_TRIED
) {
    fun text(rejected: Int): String = "$id (" + listOf(
        if (visible) "видна" else "НЕ видна",
        if (enabled) "включена" else "НЕ включена",
        if (clickable) "кликабельна" else "сама не кликабельна",
        "рамка $bounds",
        result.text + if (rejected > 1) " ×$rejected" else ""
    ).joinToString(", ") + ")"
}

/** Ход одного нажатия 231: что видели и что ответил Навигатор. Нужен, чтобы в отказе назвать причину. Без Android SDK. */
internal class VoiceClickTrace {
    private val nodes = LinkedHashMap<String, VoiceNode>()
    private val rejected = HashMap<String, Int>()
    var tries = 0
        private set
    /** Нажатие ушло, ответа нет: больше в этот вызов не нажимаем. */
    var unanswered = false
        private set
    /** В последней попытке был отказ: окну нужно чуть больше времени. */
    var rejectedNow = false
        private set

    fun nextTry() {
        tries++
        rejectedNow = false
    }

    fun seen(n: VoiceNode) {
        if (n.result == ClickResult.NO_ANSWER) unanswered = true
        if (n.result == ClickResult.REJECTED) {
            rejectedNow = true
            rejected[n.id] = (rejected[n.id] ?: 0) + 1
        }
        if (n.id in nodes || nodes.size < MAX_NODES) nodes[n.id] = n
    }

    fun unansweredText(): String = "голос: Навигатор: нажатие отправлено (${nodes.values.firstOrNull { it.result == ClickResult.NO_ANSWER }?.id}), " +
        "но Навигатор не ответил — повторно не нажимаю, чтобы не выключить микрофон"

    /** Итог неудачи. Пустые и окна, и активное — дело не в Навигаторе: здоровой службе SystemUI виден всегда. */
    fun failText(windows: List<String>, active: String?, similar: String, tookMs: Long): String {
        val where = "окна=[${windows.distinct().joinToString(",")}], активное=$active, похожие id=[$similar]"
        val spent = "попыток $tries за ${"%.1f".format(java.util.Locale.US, tookMs / 1000.0)} с"
        return "голос: Навигатор: " + when {
            blind(windows, active) -> "служба доступности не видит ни одного окна — $where, $spent"
            nodes.isNotEmpty() -> "кнопка голосового поиска найдена, но не нажата — " +
                nodes.values.joinToString("; ") { it.text(rejected[it.id] ?: 0) } + "; $spent; $where"
            else -> "кнопка голосового поиска не найдена — $where, $spent; откройте карту или маршрут и нажмите значок голоса"
        }
    }

    companion object {
        private const val MAX_NODES = 4

        fun blind(windows: List<String>, active: String?): Boolean = windows.isEmpty() && active == null
    }
}
