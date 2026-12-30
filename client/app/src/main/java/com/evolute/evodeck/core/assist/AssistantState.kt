package com.evolute.evodeck.core.assist

import com.evolute.evodeck.core.MuteVoicePlan
import com.evolute.evodeck.core.wheel.WheelVoice

/**
 * Кто отвечает на кнопку голоса и слышно ли штатного помощника (Sera) — словами, для журнала и пакета логов.
 * Это две разные вещи: кнопку ведёт EvoKeys (docs/WHEEL-KEYS.md §12), а звук глушит отдельный тумблер
 * (docs/MUTE-VOICE.md). Без Android, только разбор текста.
 */
object AssistantState {

    const val MUTE_TOGGLE = "«Глушить голос штатного ассистента»"

    /**
     * Строка журнала при старте и после каждой смены раскладки или получателя. [stock] — кнопка по настройке целиком у Sera
     * (токена `nosera` нет), [voiceState] — последний ответ EvoKeys, пусто — ещё не отвечал.
     */
    fun line(target: String, stock: Boolean, voiceState: String, want: MuteVoicePlan.Want): String = "помощник: кнопка 231 — " + when {
        !stock -> "ведёт EvoDeck, получатель «$target»"
        "sera=off" in voiceState -> "по настройке у Sera. $UNTIL_RESTART"
        else -> "у штатной Sera, EvoDeck не вмешивается"
    } + "; " + MuteVoicePlan.describe(want)

    /** Сцену 517 регистрирует только сама Sera при своём старте. */
    const val UNTIL_RESTART = "На кнопку она вернётся после своего перезапуска или перезагрузки ГУ, до тех пор нажатие передаёт ей EvoDeck"

    // ------------------------------------------------------------ device-voice-*.txt

    /** Раздел `=== name` до следующего. */
    private fun section(raw: String, name: String): List<String>? {
        val lines = raw.lines()
        val at = lines.indexOfFirst { it.trim() == "=== $name" }
        return if (at < 0) null else lines.drop(at + 1).takeWhile { !it.startsWith("=== ") }
    }

    private fun value(lines: List<String>?, key: String): String? =
        lines?.firstOrNull { it.startsWith("$key=") }?.substringAfter('=')?.trim()

    /** Чего в выводе нет, то «не прочитано», а не «нет». */
    fun explain(raw: String): String {
        val a = section(raw, "assistant")
        val target = Regex("name=\"voice_target\">([^<]*)<").find(raw)?.groupValues?.get(1)
        val active = value(a, "active")
        val nosera = active?.split(' ')?.contains("nosera")
        val remap = value(a, "f_wheel_remap")
        val out = ArrayList<String>()

        val route = section(raw, "voice 231 route").orEmpty().map { it.trim() }
        // Блок 231 — от заголовка до первой строки другого вида: ниже идёт такой же список долгого нажатия.
        val at = route.indexOfFirst { it == "mKeycodeMap.keycode: 231" }
        val onKey = if (at < 0) null else route.drop(at + 1).takeWhile { it.startsWith("mKeycodeMap index:") }.any { SCENE.containsMatchIn(it) }
        val registered = route.any { it.startsWith("mCallbackList index:") && it.endsWith("list.sceneType: 517") }
        out += "кнопка 231: " + when {
            onKey == null -> "маршрут не прочитан"
            onKey && nosera == true -> "Sera ещё на кнопке, хотя EvoKeys должен был её снять"
            onKey -> "отвечает штатная Sera"
            !registered -> "Sera кнопку не зарегистрировала (не запущена или ещё стартует)"
            nosera == true -> "Sera снята с кнопки по настройке: получатель «${target ?: "system"}»" +
                (if ((target ?: "system") == "system") ", но на долгое или двойное назначено своё — нажатие ведёт EvoDeck и сам вызывает Sera" else "")
            nosera == null -> "Sera снята с кнопки, список EvoDeck не прочитан"
            else -> "Sera снята с кнопки раньше. $UNTIL_RESTART"
        }
        if (remap == "false") out += "тумблер кнопок руля выключен"

        val ps = section(raw, "voice packages")
        out += "процесс Sera: " + when {
            ps == null -> "не прочитан"
            ps.any { it.trim().endsWith(" ${AssistLaunch.ASSISTANT_PACKAGE}") && it.trim().first().isDigit() } -> "работает"
            else -> "НЕ НАЙДЕН"
        }

        val muteOn = value(a, "f_mute_voice")?.let { it == "true" }
        val op = value(a, "play_audio")
        // До 1.138 «не глушить выбранный» не было: ключа нет — значит, глушит.
        val chosen = target == WheelVoice.TARGET_SYSTEM && value(a, "f_voice_keep_chosen") == "true"
        out += "голос Sera: " + when {
            op == null || op == "?" -> "режим звука не прочитан" + if (muteOn == true) ", тумблер $MUTE_TOGGLE включён" else ""
            op == "1" && muteOn == false -> "ЗАГЛУШЁН (PLAY_AUDIO=ignore), хотя тумблер $MUTE_TOGGLE выключен: свой запрет EvoDeck снимет сам, " +
                "чужой — включить и выключить тумблер"
            op == "1" && chosen -> "ЕЩЁ ЗАГЛУШЁН (PLAY_AUDIO=ignore), хотя помощник выбран на руле: EvoDeck вернёт звук при ближайшей проверке"
            op == "1" -> "ЗАГЛУШЁН тумблером $MUTE_TOGGLE (PLAY_AUDIO=ignore): на кнопку и на имя она отвечает, но молча"
            muteOn == true -> "звучит при включённом тумблере $MUTE_TOGGLE" + if (chosen) ": помощник выбран на руле" else ""
            else -> "не заглушён EvoDeck"
        }

        val settings = section(raw, "voice settings").orEmpty().filter { "name=" in it }
        if (settings.isNotEmpty() && settings.all { it.trim().endsWith("value=\"\"") }) {
            out += "voice_interaction_service, voice_recognition_service, assistant пустые: на F515 кнопка и Sera ими не пользуются; EvoDeck их только читает"
        }
        return out.joinToString("\n")
    }

    private val SCENE = Regex("""sceneType: 517\b""")
}
