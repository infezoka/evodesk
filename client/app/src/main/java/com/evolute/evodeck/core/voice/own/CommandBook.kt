package com.evolute.evodeck.core.voice.own

import com.evolute.evodeck.core.voice.own.VoiceAction.Car
import com.evolute.evodeck.core.voice.own.VoiceAction.Comfort
import com.evolute.evodeck.core.voice.own.VoiceAction.Media
import com.evolute.evodeck.core.voice.own.VoiceAction.Music
import com.evolute.evodeck.core.voice.own.VoiceAction.NaviPlace
import com.evolute.evodeck.core.voice.own.VoiceAction.Place
import com.evolute.evodeck.core.voice.own.VoiceAction.Playback
import com.evolute.evodeck.core.voice.own.VoiceAction.Switch

/**
 * Команды, которые говорят одними и теми же словами. Список служит дважды: словарём для второго прохода распознавания (по словарю модель
 * ошибается в разы реже, docs/VOICE-OWN.md) и таблицей «фраза → действие». Фраза должна совпасть целиком: «открой окна наполовину» и
 * «закрой окна кроме моего» — не «открой окна».
 *
 * Слова обязаны быть в словаре модели: чужое она молча выбрасывает. Список сверен с vosk-model-small-ru-0.22.
 */
object CommandBook {

    private fun say(verbs: List<String>, what: List<String>): List<String> = verbs.flatMap { v -> what.map { "$v $it" } }
    private fun list(s: String): List<String> = s.split('|').map { it.trim() }.filter { it.isNotEmpty() }

    private val GLASS = list("окна|окно|все окна|стекла|все стекла")
    private val ON = list("включи|включить")
    private val OFF = list("выключи|выключить|отключи")
    private val GENRES = list("рок|джаз|рэп|шансон|блюз|классику|поп музыку|рок музыку|электронную музыку|спокойную музыку|любимое|хиты|новинки")

    /** Жанр в словах поиска; прочие ищем как сказано. */
    private val GENRE_QUERY = mapOf(
        "классику" to "классика", "поп музыку" to "поп", "рок музыку" to "рок", "электронную музыку" to "электронная музыка",
        "спокойную музыку" to "спокойная музыка"
    )

    val phrases: Map<String, VoiceAction> = LinkedHashMap<String, VoiceAction>().apply {
        fun add(a: VoiceAction, all: List<String>) = all.forEach { put(it, a) }

        add(Car("car.windows.close_all"), say(list("закрой|закрыть|подними"), GLASS))
        add(Car("car.windows.open_all"), say(list("открой|открыть|опусти"), GLASS))
        add(Car("car.sunroof.close"), say(list("закрой|закрыть"), list("люк")))
        add(Car("car.sunroof.open"), say(list("открой|открыть"), list("люк")))
        add(Car("car.sunshade.close"), say(list("закрой|закрыть"), list("шторку|шторку люка|штору")))
        add(Car("car.sunshade.open"), say(list("открой|открыть"), list("шторку|шторку люка|штору")))

        add(Playback(Media.PAUSE), list("пауза|паузу|поставь на паузу|поставь музыку на паузу|стоп|останови|останови музыку|выключи музыку|отключи музыку|хватит музыки"))
        add(Playback(Media.PLAY), list("продолжи|продолжай|продолжить|продолжи музыку|играй|играй дальше"))
        add(
            Playback(Media.NEXT),
            list("дальше|следующий|следующий трек|следующая|следующая песня|следующую песню|включи следующий трек|включи следующую песню|другую песню|переключи|переключи песню|переключи трек")
        )
        add(Playback(Media.PREVIOUS), list("назад|предыдущий|предыдущий трек|предыдущая песня|предыдущую песню|включи предыдущую песню|включи предыдущий трек"))
        add(Playback(Media.LOUDER), list("громче|погромче|сделай громче|сделай погромче|сделай музыку громче|прибавь громкость|прибавь звук|добавь громкость|увеличь громкость"))
        add(Playback(Media.QUIETER), list("тише|потише|сделай тише|сделай потише|сделай музыку тише|убавь громкость|убавь звук|уменьши громкость"))

        val play = list("включи|поставь|запусти")
        add(Music(""), say(play, list("музыку|музыка|что-нибудь")) + list("хочу музыку"))
        add(Music(MY_WAVE), say(play, list("мою волну|волну")) + "моя волна")
        for (g in GENRES) add(Music(GENRE_QUERY[g] ?: g), say(play, listOf(g)))
        add(Music("спокойная музыка"), say(play, list("что-нибудь спокойное")))
        add(Music("", inNavi = true), say(play, list("музыку в навигаторе|музыку навигаторе")))
        add(Music(MY_WAVE, inNavi = true), say(play, list("мою волну в навигаторе")))

        add(NaviPlace(Place.HOME), list("домой|поехали домой|едем домой|маршрут домой|проложи маршрут домой|построй маршрут домой|проложи маршрут до дома|отвези меня домой|веди домой"))
        add(NaviPlace(Place.WORK), list("поехали на работу|едем на работу|маршрут на работу|проложи маршрут на работу|построй маршрут на работу|проложи маршрут до работы|отвези меня на работу"))
        add(VoiceAction.NaviOpen, list("открой навигатор|включи навигатор|запусти навигатор|покажи карту|открой карту"))
        for ((said, find) in listOf(
            "заправка" to "заправка", "парковка" to "парковка", "аптека" to "аптека", "мойка" to "автомойка", "больница" to "больница"
        )) {
            val it = said.dropLast(1) + "у"
            add(VoiceAction.Navi(find, route = false), listOf("где ближайшая $said", "ближайшая $said", "найди ближайшую $it", "найди $it", "где $said"))
        }

        add(VoiceAction.TempStep(+1.0), list("теплее|сделай теплее|сделай потеплее|потеплее|мне холодно|прибавь температуру|прибавь тепла"))
        add(VoiceAction.TempStep(-1.0), list("холоднее|сделай холоднее|сделай прохладнее|прохладнее|мне жарко|убавь температуру"))
        for (t in TEMP_WORDS) {
            val c = VoiceAction.Temp(SpokenNumbers.first(t)!!.toDouble())
            add(c, say(list("поставь температуру|сделай|установи температуру"), listOf(gradus(t))) + say(list("поставь температуру|температура"), listOf(t)))
        }

        fun switch(s: Switch, names: List<String>) {
            add(Comfort(s, true), say(ON, names))
            add(Comfort(s, false), say(OFF, names))
        }
        switch(Switch.AC, list("кондиционер"))
        switch(Switch.REAR_GLASS, list("обогрев заднего стекла|обогрев стекла|подогрев заднего стекла"))
        switch(Switch.FRONT_GLASS, list("обогрев лобового стекла|обдув лобового стекла|подогрев лобового стекла"))
        switch(Switch.SEAT_HEAT, list("подогрев сиденья|подогрев сидения|подогрев сидений|обогрев сиденья|подогрев кресла"))
        switch(Switch.SEAT_VENT, list("вентиляцию сиденья|вентиляцию сидения|вентиляцию кресла|обдув сиденья"))
        switch(Switch.WHEEL_HEAT, list("подогрев руля|обогрев руля"))

        // Поняты нарочно: иначе словарный проход услышал бы в них ближайшую разрешённую команду.
        val locked = VoiceAction.Refuse(LOCKED)
        add(locked, say(list("открой|закрой|открыть|закрыть"), list("багажник|дверь|двери|капот|машину|замки")) + list("заблокируй двери|разблокируй двери"))
        val dont = VoiceAction.Refuse(NEGATED)
        add(dont, say(list("не открывай|не закрывай"), list("окна|окно|люк|шторку|ничего")) + say(list("не включай|не выключай"), list("музыку|ничего")))
        add(dont, list("отмена|ничего|не надо|забудь|ничего не надо"))
    }

    const val MY_WAVE = "моя волна"
    const val LOCKED = "Двери, багажник, капот и замки голосом не открываю"
    const val NEGATED = "Хорошо, ничего не делаю"

    // ------------------------------------------------------------------ «Точно открыть?»

    val YES: Set<String> = list("да|да открывай|открывай|да открой|открой|да точно|подтверждаю|да открыть").toSet()
    val NO: Set<String> = list("нет|не надо|отмена|нет не надо|не открывай|нет не открывай|стоп").toSet()

    /** Похожие на «да» и «нет» слова: без них словарный проход услышал бы согласие в любом шорохе. */
    private val DECOYS = list("дай|так|там|вода|куда|когда|туда|дом|дома|мне|нам|не|ну|вот|как|что|это|он|она|мы|на|за|под|тут|радио|дорога|поворот")

    fun grammar(): List<String> = phrases.keys.toList()
    fun confirmGrammar(): List<String> = (YES + NO + DECOYS).toList()

    private val TEMP_WORDS: List<String>
        get() = list(
            "шестнадцать|семнадцать|восемнадцать|девятнадцать|двадцать|двадцать один|двадцать два|двадцать три|двадцать четыре|двадцать пять|" +
                "двадцать шесть|двадцать семь|двадцать восемь"
        )

    private fun gradus(t: String): String = t + when (t.substringAfterLast(' ')) {
        "один" -> " градус"
        "два", "три", "четыре" -> " градуса"
        else -> " градусов"
    }
}
