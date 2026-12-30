package com.evolute.evodeck.core.wheel

import com.evolute.evodeck.core.climate.ClimateControl

/**
 * Жест кнопки руля. Агент `evo-keys.js` присылает только [SINGLE] и [LONG];
 * [DOUBLE] рождается на стороне Android ([WheelGestureDetector]) и в сокет
 * никогда не приходит.
 */
enum class WheelGesture(val title: String) {
    SINGLE("одно"),
    DOUBLE("двойное"),
    LONG("долгое");

    companion object {
        fun byToken(text: String?): WheelGesture? =
            entries.firstOrNull { it.name.equals(text?.trim(), ignoreCase = true) }
    }
}

/** Группы действий в списке выбора (UI и документация). */
enum class WheelActionGroup(val title: String) {
    NONE("Без действия"),
    MEDIA("Медиа"),
    APP("Приложения"),
    VOICE("Голос"),
    VOLUME("Громкость"),
    CLIMATE("Климат"),
    SCREEN("Экраны EvoDeck")
}

/**
 * Действие кнопки. [name] — стабильный токен для хранения (SharedPreferences),
 * поэтому enum-константы не переименовывать без миграции.
 *
 * [confirmed] = false означает «команды на этой машине нет»: такое действие не
 * предлагается как рабочее, а если оно уже было назначено — не выполняется.
 * Сюда попадают только заведомо неподтверждённые F515-команды (забор воздуха).
 */
enum class WheelAction(
    val group: WheelActionGroup,
    val title: String,
    val hint: String = "",
    /** Нужен аргумент: пакет ([WheelAction.APP]) или экран ([WheelAction.SCREEN]). */
    val needsArg: Boolean = false,
    val confirmed: Boolean = true,
    /** Элемент климата из `core/climate`; null — действие не про климат. */
    val climate: ClimateControl? = null
) {
    NONE(WheelActionGroup.NONE, "Не назначено", "Кнопка ничего не делает"),

    // ------------------------------------------------------------- Медиа
    MEDIA_PLAY_PAUSE(
        WheelActionGroup.MEDIA, "Играть / пауза",
        "Яндекс Музыка: после холодного старта запустит её сама"
    ),
    MEDIA_NEXT(WheelActionGroup.MEDIA, "Следующий трек", "Яндекс Музыка (TransportControls)"),
    MEDIA_PREVIOUS(WheelActionGroup.MEDIA, "Предыдущий трек", "Яндекс Музыка (TransportControls)"),
    MUSIC_YANDEX(
        WheelActionGroup.MEDIA, "Открыть Яндекс Музыку",
        "Только приложение, без запуска трека"
    ),
    MUSIC_LIKE(
        WheelActionGroup.MEDIA, "Лайк (Яндекс Музыка)",
        "Текущий трек в «Мне нравится»; повторно не снимает. Lite: команда сессии, " +
            "откат — root-broadcast (на машине не проверено)"
    ),
    MUSIC_DISLIKE(
        WheelActionGroup.MEDIA, "Дизлайк (Яндекс Музыка)",
        "«Не нравится» текущему треку. Lite: команда сессии, откат — root-broadcast " +
            "(на машине не проверено)"
    ),
    MUSIC_SEARCH(
        WheelActionGroup.MEDIA, "Поиск в Яндекс Музыке",
        "Открывает вкладку поиска; не получилось — просто приложение, причина в журнале"
    ),
    CAR_DRIVE_MODE(
        WheelActionGroup.MEDIA, "Режим езды: ЭКО → Комфорт → Спорт",
        "ID_SETTING_DRIVE_MODE через голосовой процесс"
    ),
    CAR_POWER_MODE(
        WheelActionGroup.MEDIA, "Электро ↔ приоритет топлива",
        "ID_VCH_POWER_MODE (1 ↔ 4)"
    ),

    // ------------------------------------------------------------ Голос
    VOICE(
        WheelActionGroup.VOICE, "Голосовой ассистент",
        "Помощник сразу слушает: штатный, Алиса, Алиса в Навигаторе или другой — для каждого нажатия свой"
    ),
    ASSISTANT(
        WheelActionGroup.VOICE, "Вызвать штатного помощника",
        "Всегда Sera, даже если голос с руля отдан Навигатору. Нужен root ADB"
    ),

    // -------------------------------------------------------- Громкость
    VOLUME_UP(WheelActionGroup.VOLUME, "Громче"),
    VOLUME_DOWN(WheelActionGroup.VOLUME, "Тише"),
    VOLUME_MUTE(WheelActionGroup.VOLUME, "Выключить / включить звук"),

    // ----------------------------------------------------------- Климат
    CLIMATE_TEMP_UP(
        WheelActionGroup.CLIMATE, "Температура +0,5 °C",
        "Нужен свежий снимок климата и разрешение владельца",
        climate = ClimateControl.TEMP
    ),
    CLIMATE_TEMP_DOWN(
        WheelActionGroup.CLIMATE, "Температура −0,5 °C",
        "Нужен свежий снимок климата и разрешение владельца",
        climate = ClimateControl.TEMP
    ),
    CLIMATE_FAN_UP(
        WheelActionGroup.CLIMATE, "Вентилятор сильнее",
        "Следующая ступень; подтверждение владельца",
        climate = ClimateControl.FAN
    ),
    CLIMATE_FAN_DOWN(
        WheelActionGroup.CLIMATE, "Вентилятор слабее",
        "Предыдущая ступень; подтверждение владельца",
        climate = ClimateControl.FAN
    ),
    CLIMATE_AIRFLOW_NEXT(
        WheelActionGroup.CLIMATE, "Обдув: следующий режим",
        "Лицо → лицо и ноги → ноги",
        climate = ClimateControl.AIRFLOW
    ),
    CLIMATE_DEFROST(
        WheelActionGroup.CLIMATE, "Обдув стекла",
        "Переключатель; подтверждение владельца",
        climate = ClimateControl.DEFROST
    ),
    CLIMATE_AUTO(
        WheelActionGroup.CLIMATE, "AUTO",
        "На F515 только включается",
        climate = ClimateControl.AUTO
    ),
    CLIMATE_AC(
        WheelActionGroup.CLIMATE, "A/C",
        "Переключатель; нужен известный снимок",
        climate = ClimateControl.AC
    ),
    CLIMATE_RECIRC(
        WheelActionGroup.CLIMATE, "Забор воздуха",
        "Переключатель; статус 0x214004b8",
        climate = ClimateControl.RECIRC
    ),

    // ------------------------------------------------------------ Экраны
    SCREEN(
        WheelActionGroup.SCREEN, "Открыть экран EvoDeck",
        "Главный, климат, приборка, файлы, кнопки руля…",
        needsArg = true
    ),

    // -------------------------------------------------------- Приложения
    APP(
        WheelActionGroup.APP, "Запустить приложение",
        "Любой пакет с иконкой",
        needsArg = true
    );

    companion object {
        /** Действия, которые безопасно предлагать в списке выбора. */
        val assignable: List<WheelAction> = entries.filter { it != NONE }

        fun byToken(text: String?): WheelAction? =
            entries.firstOrNull { it.name.equals(text?.trim(), ignoreCase = true) }
    }
}

/** Назначение одного жеста одной кнопки. [arg] — пакет для APP, токен экрана для SCREEN. */
data class WheelBinding(
    val action: WheelAction = WheelAction.NONE,
    val arg: String = ""
) {
    val isNone: Boolean get() = action == WheelAction.NONE

    /** Как показывать «пустое» назначение. */
    companion object {
        val EMPTY = WheelBinding()
    }
}

/**
 * Весь мапинг: keyCode → жест → назначение. Хранятся только явные назначения;
 * отсутствующие берутся из [WheelDefaults]. Так сброс к умолчанию — это просто
 * удаление сохранённого текста, а новые умолчания подхватываются сами.
 */
data class WheelMapping(private val rows: Map<Int, Map<WheelGesture, WheelBinding>> = emptyMap()) {

    fun binding(keyCode: Int, gesture: WheelGesture): WheelBinding =
        rows[keyCode]?.get(gesture) ?: WheelDefaults.binding(keyCode, gesture)

    /** Пользователь сам решил, что на этом жесте (в том числе «ничего»). */
    fun isExplicit(keyCode: Int, gesture: WheelGesture): Boolean = rows[keyCode]?.containsKey(gesture) == true

    fun withBinding(keyCode: Int, gesture: WheelGesture, binding: WheelBinding): WheelMapping {
        val copy = rows.mapValuesTo(LinkedHashMap()) { it.value.toMutableMap() }
        copy.getOrPut(keyCode) { HashMap() }[gesture] = binding
        return WheelMapping(copy)
    }

    /** Убрать явное назначение: снова действует умолчание. */
    fun without(keyCode: Int, gesture: WheelGesture): WheelMapping {
        if (!isExplicit(keyCode, gesture)) return this
        val copy = rows.mapValuesTo(LinkedHashMap<Int, Map<WheelGesture, WheelBinding>>()) { it.value.toMap() }
        val left = copy.getValue(keyCode) - gesture
        if (left.isEmpty()) copy.remove(keyCode) else copy[keyCode] = left
        return WheelMapping(copy)
    }

    /**
     * Показать кнопку в редакторе без назначения (явная строка SINGLE NONE переживает
     * сохранение). Агент её не перехватывает, пока не назначено действие.
     */
    fun withKey(keyCode: Int): WheelMapping =
        if (rows.containsKey(keyCode) || WheelKeys.CATALOG.any { it.code == keyCode }) this
        else withBinding(keyCode, WheelGesture.SINGLE, WheelBinding.EMPTY)

    /** Кнопки для UI: каталожные + всё, что реально встречалось в мапинге. */
    fun keyCodes(): List<Int> =
        (WheelKeys.CATALOG.map { it.code } + rows.keys).distinct().sorted()

    /** Коды, которых нет в каталоге (пришли от агента, назначены вручную). */
    fun extraKeyCodes(): List<Int> = rows.keys.filter { code ->
        WheelKeys.CATALOG.none { it.code == code }
    }.sorted()

    /** Все явные назначения в стабильном порядке — для хранения и тестов. */
    fun entries(): List<Pair<Int, Map<WheelGesture, WheelBinding>>> =
        rows.toSortedMap().map { (code, gs) -> code to gs.toSortedMap() }

    /** Ничего не переопределено относительно умолчаний. */
    fun isDefault(): Boolean = rows.all { (code, gestures) ->
        gestures.all { (gesture, binding) -> binding == WheelDefaults.binding(code, gesture) }
    }

    fun detail(keyCode: Int, gesture: WheelGesture): String {
        val b = binding(keyCode, gesture)
        return if (b.isNone) "" else b.arg
    }
}

/** Кнопки, которые присылает `evo-keys.js` (`KEYS` в агенте). */
data class WheelKeyInfo(val code: Int, val title: String, val hint: String)

object WheelKeys {
    /** KEYCODE_MEDIA_PLAY_PAUSE. */
    const val KEY_PLAY_PAUSE = 85

    /** KEYCODE_MEDIA_NEXT. */
    const val KEY_NEXT = 87

    /** KEYCODE_MEDIA_PREVIOUS. */
    const val KEY_PREVIOUS = 88

    /** KEYCODE_VOICE_ASSIST. */
    const val KEY_VOICE = 231

    /** Вендорский KEYCODE_CUSTOMIZE (`ts.car.service.input.HardkeyConstrants.KEYCODE_MAP`). */
    const val KEY_CUSTOMIZE = 502

    /** KEYCODE_VOLUME_UP / DOWN / MUTE (колесо громкости руля). */
    const val KEY_VOLUME_UP = 24
    const val KEY_VOLUME_DOWN = 25
    const val KEY_VOLUME_MUTE = 164

    val CATALOG = listOf(
        WheelKeyInfo(KEY_PLAY_PAUSE, "Play / Pause", "Медиа: пуск и пауза"),
        WheelKeyInfo(KEY_NEXT, "Следующий трек", "Медиа: вправо"),
        WheelKeyInfo(KEY_PREVIOUS, "Предыдущий трек", "Медиа: влево"),
        WheelKeyInfo(KEY_VOICE, "Голос", "Кнопка ассистента. Долгое срабатывает через 0,7 с — дольше не держите"),
        // Подтверждена нажатием 2026-12-20 (`other key=502`): правый блок руля.
        WheelKeyInfo(KEY_CUSTOMIZE, "★ Настраиваемая", "KEYCODE_CUSTOMIZE (502): штатно — сцена «кнопка»/AVM")
    )

    fun info(code: Int): WheelKeyInfo? = CATALOG.firstOrNull { it.code == code }

    /**
     * Полный список аппаратных кодов, которые знает стек ввода ГУ F515
     * (`KEYCODE_MAP` в ts-platform-library, `/system/etc/data/keycode-ui.xml`): все они
     * фильтром приходят в `HardKeyInputService.onKeyEvent`. Есть ли каждая кнопка физически на
     * руле — видно только по нажатию (`other key=` в `agent.log`); здесь только подписи.
     */
    private val ANDROID_NAMES = mapOf(
        24 to "Громкость +", 25 to "Громкость −", 164 to "Без звука",
        5 to "Телефон: ответить", 6 to "Телефон: сбросить",
        501 to "Камера 360° (AVM)", 503 to "Режим / источник (MODE)", 504 to "OK приборки (IC_OK)"
    )

    fun title(code: Int): String = info(code)?.title ?: ANDROID_NAMES[code] ?: "Кнопка $code"

    /** Карточка редактора для любого кода. */
    fun infoOrGeneric(code: Int): WheelKeyInfo =
        info(code) ?: WheelKeyInfo(
            code, title(code),
            "Без назначения — работает штатно; назначьте действие, чтобы EvoDeck её перехватил"
        )
}

/**
 * Умолчания. Медиа-кнопки ведут в Яндекс Музыку (см. `WheelMedia`), голос — в
 * выбранного получателя. Двойное нажатие по умолчанию не назначено: на этой
 * машине оно не подтверждено ни одним штатным сценарием, а «пустое» действие
 * безопаснее случайного запуска.
 */
object WheelDefaults {
    fun binding(keyCode: Int, gesture: WheelGesture): WheelBinding {
        if (gesture != WheelGesture.SINGLE) return WheelBinding.EMPTY
        return when (keyCode) {
            WheelKeys.KEY_VOICE -> WheelBinding(WheelAction.VOICE)
            // 85/87/88 и 24/25/164 по умолчанию НЕ назначены: работают штатно
            // (медиа-кнопки — системный активный поток), пока пользователь не
            // назначит действие в редакторе «Кнопки руля».
            else -> WheelBinding.EMPTY
        }
    }

    fun mapping(): WheelMapping = WheelMapping()

    /**
     * Кнопка голоса, отданная не штатному помощнику: долгое — вызвать штатного, двойное — поиск в
     * Яндекс Музыке. Одиночное не меняется, но начинает ждать второго нажатия (350 мс). Явные
     * назначения, включая «ничего», остаются. Не умолчание, а разовая запись
     * ([WheelMappingStore.seedVoice]): её видно в редакторе и можно убрать насовсем.
     * null — менять нечего.
     */
    fun seedVoice(mapping: WheelMapping, voiceTarget: String): WheelMapping? {
        val key = WheelKeys.KEY_VOICE
        if (voiceTarget == WheelVoice.TARGET_SYSTEM || mapping.binding(key, WheelGesture.SINGLE).isNone) return null
        return SEED.entries.filter { !mapping.isExplicit(key, it.key) }
            .fold(mapping) { m, (g, b) -> m.withBinding(key, g, b) }
            .takeIf { it != mapping }
    }

    private val SEED = mapOf(
        WheelGesture.LONG to WheelBinding(WheelAction.ASSISTANT),
        WheelGesture.DOUBLE to WheelBinding(WheelAction.MUSIC_SEARCH)
    )

    /** Что [seedVoice] назначил бы сам: это не выбор человека. */
    fun seedable(mapping: WheelMapping): Set<WheelGesture> =
        SEED.keys.filterTo(LinkedHashSet()) { !mapping.isExplicit(WheelKeys.KEY_VOICE, it) }

    /**
     * Обратное [seedVoice], когда голос вернули штатному помощнику: с этими назначениями EvoKeys держал бы Sera снятой с
     * кнопки. Убираются только [auto] — назначенные самим EvoDeck — и только если они те же. null — менять нечего.
     */
    fun unseedVoice(mapping: WheelMapping, auto: Set<WheelGesture>): WheelMapping? {
        val key = WheelKeys.KEY_VOICE
        return SEED.entries.filter { (g, b) -> g in auto && mapping.isExplicit(key, g) && mapping.binding(key, g) == b }
            .fold(mapping) { m, (g, _) -> m.without(key, g) }
            .takeIf { it != mapping }
    }
}

/**
 * Хранение мапинга: простой текстовый формат без зависимостей (проверяется на
 * JVM). Первая строка — версия, дальше `код ЖЕСТ ДЕЙСТВИЕ [аргумент]`.
 * Пишутся все явные назначения, включая NONE, иначе снятие действия не
 * переживёт перезапуск: NONE в строке — это «переопределить умолчание».
 */
object WheelMappingCodec {
    const val HEADER = "v1"

    fun encode(mapping: WheelMapping): String = buildString {
        append(HEADER).append('\n')
        for ((code, gestures) in mapping.entries()) {
            for ((gesture, binding) in gestures) {
                append(code).append(' ')
                append(gesture.name).append(' ')
                append(binding.action.name)
                val arg = binding.arg.trim()
                if (arg.isNotEmpty() && arg.none { it.isWhitespace() }) append(' ').append(arg)
                append('\n')
            }
        }
    }

    /** Неизвестные строки/токены игнорируются: старый конфиг не ломает сервис. */
    fun decode(text: String?): WheelMapping {
        if (text.isNullOrBlank()) return WheelDefaults.mapping()
        var mapping = WheelMapping()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty() || line == HEADER) continue
            val parts = line.split(Regex("\\s+"), limit = 4)
            if (parts.size < 3) continue
            val code = parts[0].toIntOrNull() ?: continue
            if (code !in 1..999) continue
            val gesture = WheelGesture.byToken(parts[1]) ?: continue
            if (parts[2] == WheelAction.NONE.name) {
                mapping = mapping.withBinding(code, gesture, WheelBinding.EMPTY)
                continue
            }
            val action = WheelAction.byToken(parts[2]) ?: continue
            if (action == WheelAction.NONE) continue
            var arg = parts.getOrNull(3)?.trim().orEmpty()
            if (action.needsArg && arg.isEmpty()) continue
            if (action == WheelAction.SCREEN && WheelScreen.byToken(arg) == null) continue
            if (arg.any { it.isWhitespace() }) arg = arg.substringBefore(' ')
            mapping = mapping.withBinding(code, gesture, WheelBinding(action, arg))
        }
        return mapping
    }
}
