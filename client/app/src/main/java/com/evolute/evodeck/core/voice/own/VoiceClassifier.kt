package com.evolute.evodeck.core.voice.own

import java.util.Locale

/**
 * Фраза → действие. Чистая логика: без сети, без Android и без помощника прошивки.
 *
 * Сначала — целые фразы [CommandBook]. Дальше: отказ («не открывай», «открой багажник»), управление плеером, музыка, маршрут, адрес. Слова
 * сверяются целиком: «улица Попова» — не поп, «проспект Рокоссовского» — не рок. Ничего не подошло — [VoiceAction.Unknown], и ничего не
 * запускается.
 */
object VoiceClassifier {

    /** Длиннее — не команда, а разговор в салоне. */
    private const val WORDS_MAX = 14

    private const val B = "(?:^|[^а-яa-z0-9])"
    private const val E = "(?![а-яa-z0-9])"

    private const val PLAY_WORDS = "включи|включить|поставь|поставить|сыграй|запусти|вруби|воспроизведи"
    private val PLAY = Regex("$B(?:$PLAY_WORDS)$E")
    private val PLAY_START = Regex("^(?:$PLAY_WORDS|найди|хочу послушать)$E")
    private val MUSIC_NOUN = Regex(
        "$B(?:музык[ауие]|музыкой|песн[яюие]|песней|песен|песенк[ауи]|трек(?:и|а|ов)?|альбом(?:ы|а|ов)?|плейлист(?:ы|а|ов)?|плеер|радио|" +
            "исполнител[ьяи]|групп[ауы]|саундтрек(?:и|а)?|подборк[ауи]|микс(?:ы|а)?|композици[яюи]|мелоди[яюи]|волн[ауые])$E"
    )
    /** Без «включи» эти слова ничего не значат: «любимый ресторан», «классика». */
    private val MUSIC_STYLE = Regex(
        "$B(?:рок|поп|джаз|шансон|блюз|рэп|реп|хип-хоп|классик[ау]|классическ[а-я]+|электроник[ау]|электронн[а-я]+|релакс|хит(?:ы|ов)?|новинк[иу]|" +
            "любим(?:ое|ую|ые)|жанр|что-нибудь|что нибудь|что-то|что то)$E"
    )
    private val NAVI_OPEN = Regex("$B(?:открой|включи|запусти|покажи)\\s+(?:яндекс\\s+)?(?:навигатор|навигацию|маршрут|карт[уы]|дорогу)$E")
    private val NAVI_OPEN_ONLY = Regex("^(?:открой|включи|запусти|покажи)\\s+(?:яндекс\\s+)?(?:навигатор|навигацию|карт[уы])$")
    private val GO = Regex(
        "^(?:(?:ну|а|давай|пожалуйста)\\s+)*(?:поехали|поедем|поезжай|едем|веди|доведи|вези|отвези|проложи|проложить|построй|построить|" +
            "маршрут|как\\s+(?:доехать|добраться|проехать)|куда\\s+(?:ехать|едем)|(?:открой|включи|запусти|покажи)\\s+(?:маршрут|дорогу))$E"
    )
    private val FIND = Regex(
        "^(?:(?:ну|а|давай|пожалуйста)\\s+)*(?:навигатор|где\\s+(?:находится|ближайш[а-я]+|найти|есть)|(?:ближайш[а-я]+)|" +
            "(?:найди|найти|покажи)\\s+(?:адрес|улиц[уы]|проспект|площадь|дорогу|маршрут|ближайш[а-я]+))$E"
    )
    /** «Продажа маршрут на Ленинградский»: глагол не разобрали, но просили ехать. */
    private val HEARD_ROUTE = Regex("^(?:[а-я]+\\s+){0,2}маршрута?\\s+")
    /** «Веди на» модель пишет как угодно. */
    private val HEARD_LEAD = Regex("^(?:виде|види|веде|ведь|иди|веду)(?=\\s+(?:на|до|в|к)\\s)")
    private val STREET = Regex("^(?:адрес|улиц[аыуе]?|улицей|проспект[ауе]?|шоссе|переулок|переулк[ауе]|бульвар[ауе]?|набережн[а-я]+|проезд[ауе]?|площад[ьи]|тупик[ауе]?|микрорайон[ауе]?)$")
    private val PLACE = Regex(
        "$B(?:азс|заправк[ауи]|автозаправк[ауи]|парковк[ауи]|стоянк[ауи]|метро|вокзал[ау]?|аэропорт[ау]?|отель|гостиниц[ауы]|аптек[ауи]|автомойк[ауи]|мойк[ауи]|" +
            "шиномонтаж|автосервис|торговый центр|супермаркет|больниц[ауы]|кафе|ресторан)$E|${B}дом\\s*\\d"
    )
    private val VOLUME = Regex("$B(?:громкост[а-я]+|громче|погромче|тише|потише)$E")
    private val LOUD = Regex("$B(?:громче|погромче|прибавь|добавь|увеличь)$E")
    private val QUIET = Regex("$B(?:тише|потише|убавь|уменьши)$E")
    private val STOP = Regex("$B(?:пауз[ауые]|стоп|выключи|выключить|отключи|останови|заглуши)$E")
    private val NEXT = Regex("$B(?:следующ[а-я]+|переключи)$E")
    private val PREVIOUS = Regex("$B(?:предыдущ[а-я]+)$E")
    private val NOT = Regex("^не\\s|${B}не\\s+(?:надо|нужно|включай|ставь|запускай|открыва[а-я]+|закрыва[а-я]+|опускай|поднимай|прокладывай|строй)$E")
    private val LOCKED = Regex("$B(?:багажник|капот|двер[ьиея]|дверью|замк[а-я]*|замок|заблокируй|разблокируй)$E")
    private val CAR_VERB = Regex("$B(?:открой|открыть|приоткрой|закрой|закрыть|подними|опусти|включи|выключи|отключи|прибавь|убавь|сделай|поставь|заблокируй|разблокируй)$E")
    private val GLASS = Regex("$B(?:окн[а-я]*|окошк[а-я]*|стекл[а-я]*|люк[а-я]*|штор[а-я]*)$E")
    private val OTHER_CAR = Regex(
        "$B(?:климат[а-я]*|кондиционер[а-я]*|печк[а-я]*|обогрев|подогрев|вентиляц[а-я]*|вентилятор[а-я]*|свет|фары|фар|дворник[а-я]*|зеркал[а-я]*|" +
            "сиден[а-я]*|кресл[а-я]*|руль|руля|температур[а-я]*|режим)$E"
    )

    /** Что модель пишет вместо сказанного, проверено на синтезированной речи (docs/VOICE-OWN.md). */
    private val AFTER_STREET = mapOf("по поводу" to "попова", "по поводом" to "попова", "по повода" to "попова", "радия" to "радио")

    fun normalize(s: String): String =
        s.lowercase(Locale.ROOT).replace('ё', 'е').replace("[unk]", " ").replace(Regex("[.,!?…;:«»\"]+"), " ").replace(Regex("\\s+"), " ").trim()

    /** «Приоткрой» модель пишет «при открой» и «приоткрыла»; словарный проход слышит «открой», а это до упора. */
    private val AJAR = Regex("(?<![а-я])при ?откр[а-я]+")

    fun classify(raw: String): VoiceAction {
        val n = normalize(raw).replace(AJAR, "приоткрой").replace(HEARD_LEAD, "веди").removePrefix("пожалуйста ").removeSuffix(" пожалуйста")
        if (n.length < 2) return VoiceAction.Unknown()
        CommandBook.phrases[n]?.let { return it }
        fun Regex.hit() = containsMatchIn(n)
        if (n.count { it == ' ' } >= WORDS_MAX) return VoiceAction.Unknown()
        if (NOT.hit()) return VoiceAction.Refuse(CommandBook.NEGATED)
        if (LOCKED.hit() && CAR_VERB.hit()) return VoiceAction.Refuse(CommandBook.LOCKED)

        val music = MUSIC_NOUN.hit()
        val go = GO.hit() || HEARD_ROUTE.hit()
        if (!go && !FIND.hit()) {
            playback(n, music)?.let { return it }
            if (music && PLAY.hit() && !NAVI_OPEN.hit() || PLAY_START.hit() && MUSIC_STYLE.hit()) return music(n)
        }
        if (NAVI_OPEN_ONLY.matches(n)) return VoiceAction.NaviOpen
        if (!go) comfort(n)?.let { return it }
        val address = address(n)
        return when {
            go || FIND.hit() || address.street || PLACE.hit() && !CAR_VERB.hit() ->
                if (address.text.isEmpty()) if (go || FIND.hit()) VoiceAction.Unknown("Куда? Скажите адрес целиком: «поехали на улицу Ленина, 5»") else VoiceAction.Unknown()
                else VoiceAction.Navi(address.text, go)
            music && PLAY_START.hit() -> music(n)
            else -> VoiceAction.Unknown()
        }
    }

    /** Управление тем, что уже играет: не поиск. «Включи следующую песню» — тоже. */
    private fun playback(n: String, music: Boolean): VoiceAction? = when {
        OTHER_CAR.containsMatchIn(n) || GLASS.containsMatchIn(n) -> null
        VOLUME.containsMatchIn(n) -> when {
            QUIET.containsMatchIn(n) -> VoiceAction.Playback(VoiceAction.Media.QUIETER)
            LOUD.containsMatchIn(n) -> VoiceAction.Playback(VoiceAction.Media.LOUDER)
            else -> null
        }
        !music -> null
        STOP.containsMatchIn(n) -> VoiceAction.Playback(VoiceAction.Media.PAUSE)
        NEXT.containsMatchIn(n) -> VoiceAction.Playback(VoiceAction.Media.NEXT)
        PREVIOUS.containsMatchIn(n) -> VoiceAction.Playback(VoiceAction.Media.PREVIOUS)
        else -> null
    }

    /** Машина, но фраза не из [CommandBook]: подсказываем, а не угадываем. */
    private fun comfort(n: String): VoiceAction? {
        if (!CAR_VERB.containsMatchIn(n)) return null
        val temp = SpokenNumbers.first(n)
        return when {
            GLASS.containsMatchIn(n) && !OTHER_CAR.containsMatchIn(n) ->
                VoiceAction.Refuse("Окна, люк и шторку двигаю только целиком: «закрой окна», «открой люк», «закрой шторку»")
            "температур" in n && temp != null -> VoiceAction.Temp(temp.toDouble())
            OTHER_CAR.containsMatchIn(n) -> VoiceAction.Refuse("Этого не умею. Могу: кондиционер, температура, обогрев стёкол, руля и сиденья водителя")
            else -> null
        }
    }

    private val IN_NAVI = Regex("\\s*(?:в\\s+навигатор[а-я]*|через\\s+навигатор)(?=\\s|$)")

    private fun music(n: String): VoiceAction {
        val inNavi = IN_NAVI.containsMatchIn(n)
        return VoiceAction.Music(musicQuery(n.replace(IN_NAVI, " ")), inNavi)
    }

    /** Что снять с начала запроса. Только с начала: «поставь песню мне бы в небо» должна искать «мне бы в небо». */
    private val LEAD = setOf(
        "пожалуйста", "яндекс", "включи", "включить", "поставь", "поставить", "сыграй", "найди", "запусти", "вруби", "воспроизведи", "давай", "хочу",
        "послушать", "нам", "музыка", "музыку", "альбом", "плейлист", "саундтрек", "подборку", "подборка", "микс", "жанр", "исполнителя", "группу",
        "группы"
    )
    private val SONG = setOf("песню", "песни", "песня", "трек", "композицию", "мелодию")
    private val ANYTHING = Regex("(?:что-нибудь|что нибудь|что-то|что то)")

    /** Запрос для поиска: без «включи/поставь/песню/группу…» в начале. Пусто — просто включить музыку. */
    fun musicQuery(raw: String): String {
        val words = normalize(raw).removeSuffix(" пожалуйста").replace(Regex("\\s+(?:в|на)\\s+(?:яндекс\\s+)?музыке$"), "").split(' ').toMutableList()
        var song = false
        while (words.isNotEmpty()) {
            val w = words.first()
            // После «песню» следующее слово — уже название: «песня группа крови».
            if (!(w in SONG || w in LEAD || !song && (w == "мне" || w == "группа" || w == "исполнитель"))) break
            if (w in SONG) song = true
            words.removeAt(0)
        }
        val q = words.joinToString(" ")
        return when {
            ANYTHING.matches(q) -> ""
            q in setOf("мою волну", "волну", "волна", "моя волна") -> CommandBook.MY_WAVE
            else -> q
        }
    }

    // ------------------------------------------------------------------ адрес

    data class Address(val text: String, val street: Boolean)

    private val LEAD_ROUTE = Regex(
        "^(?:(?:ну|а|давай|пожалуйста|открой|включи|запусти|покажи|мне|нам|нас|меня|надо|нужно|поехали|поедем|поезжай|едем|веди|доведи|вези|отвези|" +
            "проложи|проложить|построй|построить|маршрут|дорогу|дорога|навигатор|навигацию|как|доехать|добраться|проехать|куда|ехать|где|находится|" +
            "найти|найди|есть|рядом|тут|адрес|ближайш[а-я]+)\\s+)+"
    )
    private val LEAD_TO = Regex("^(?:до|на|в|во|к|ко|по|от|для)\\s+(?=\\S)")
    private val TYPE = mapOf(
        "улицы" to "улица", "улицу" to "улица", "улице" to "улица", "проспекта" to "проспект", "проспекту" to "проспект", "проспекте" to "проспект",
        "площади" to "площадь", "переулка" to "переулок", "переулку" to "переулок", "бульвара" to "бульвар", "бульвару" to "бульвар",
        "проезда" to "проезд", "набережной" to "набережная", "набережную" to "набережная", "аптеку" to "аптека", "заправку" to "заправка",
        "парковку" to "парковка", "мойку" to "автомойка", "автомойку" to "автомойка", "больницу" to "больница", "гостиницу" to "гостиница",
        "стоянку" to "стоянка", "вокзала" to "вокзал", "аэропорта" to "аэропорт"
    )
    private val ADJECTIVE = Regex(".*(?:ский|ская|ское|скую|ской|ского|цкий|цкая|ый|ий|ой|ая|яя|ое|ую|юю|ого|его)$")

    /** Адрес из фразы: без «проложи маршрут до», улица — в именительном, числа — цифрами. */
    fun address(raw: String): Address {
        var s = normalize(raw).replace(HEARD_LEAD, "веди").replace(HEARD_ROUTE, "маршрут ").replace('-', ' ')
        s = s.replace(Regex("^(поехали|едем|веди) в дверь$"), "$1 в тверь")
        for ((bad, good) in AFTER_STREET) s = s.replace(Regex("(улиц[аыуе]) $bad(?=\\s|$)"), "$1 $good")
        val lead = LEAD_ROUTE.find(s)?.value.orEmpty()
        s = s.removePrefix(lead)
        s = s.replace(LEAD_TO, "").replace(Regex("\\s+(?:рядом|поблизости|недалеко|пожалуйста)$"), "")
        var w = s.split(' ').filter { it.isNotEmpty() }
        val at = w.indexOfFirst { STREET.matches(it) }
        // «людей на проспект Рокоссовского», «маршрут ооо улице Ленина»: начало не разобрали — берём с названия улицы.
        if (at > 0 && (lead.isEmpty() || w.take(at).all { it.length <= 3 })) w = w.drop(if (ADJECTIVE.matches(w[at - 1])) at - 1 else at)
        // Одно «проспект» или «до» — ещё не адрес.
        if (w.size == 1 && (at >= 0 || w[0].length < 3)) return Address("", street = false)
        if (LEAD_ROUTE.matches("${w.joinToString(" ")} ")) return Address("", at >= 0)
        val text = SpokenNumbers.toDigits(w.joinToString(" ") { TYPE[it] ?: it })
        return Address(text, at >= 0)
    }
}
