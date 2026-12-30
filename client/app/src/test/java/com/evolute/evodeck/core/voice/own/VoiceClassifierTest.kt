package com.evolute.evodeck.core.voice.own

import com.evolute.evodeck.core.voice.VoiceCommandRegistry
import com.evolute.evodeck.core.voice.VoiceRisk
import com.evolute.evodeck.core.voice.own.VoiceAction.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceClassifierTest {

    private fun of(t: String) = VoiceClassifier.classify(t)
    private fun navi(route: Boolean, vararg said: Pair<String, String>) {
        for ((t, q) in said) assertEquals(t, Navi(q, route), of(t))
    }

    @Test
    fun routesGoToNavigatorWithCleanAddress() = navi(
        true,
        "Проложи маршрут до улицы Ленина двадцать пять" to "улица ленина 25",
        "Поехали на улицу Попова дом семь" to "улица попова дом 7",
        "Проложи маршрут на улицу по поводу дом семь" to "улица попова дом 7",
        "Веди на проспект Рокоссовского" to "проспект рокоссовского",
        "Поехали в аэропорт Шереметьево" to "аэропорт шереметьево",
        "Поехали в Тверь на улицу Советскую, 10" to "тверь на улица советскую 10",
        "Отвези меня на улицу Восьмого марта" to "улица 8 марта",
        "Как доехать до Казанского вокзала" to "казанского вокзал",
        "Проложи маршрут до улицы Радио" to "улица радио",
        "Поехали на Ленинградский проспект сто двадцать" to "ленинградский проспект 120",
        "Построй маршрут до музыкальной школы" to "музыкальной школы",
        "Пожалуйста, поехали в Химки" to "химки", "Поехали в Санкт-Петербург" to "санкт петербург",
        // Глагол не разобрали, просьба ехать ясна.
        "продажа маршрут на ленинградский проспект сто двадцать" to "ленинградский проспект 120", "ведь на проспект рокоссовского" to "проспект рокоссовского",
        "проложи маршрут ооо улице ленина двадцать пять" to "улица ленина 25", "поехали в дверь" to "тверь"
    )

    @Test
    fun searchDoesNotStartARoute() = navi(
        false,
        "Где ближайшая заправка" to "заправка", "Найди ближайшую аптеку" to "аптека", "Найди парковку" to "парковка",
        "Улица Радио дом десять" to "улица радио дом 10", "Проспект Рокоссовского" to "проспект рокоссовского", "улица Попова" to "улица попова",
        "Где находится Большой театр" to "большой театр", "Найди улицу Репина" to "улица репина",
        // Начало фразы не разобрали, а улица слышна.
        "людей на проспект рокоссовского" to "проспект рокоссовского"
    )

    @Test
    fun homeAndWork() {
        for (t in listOf("Поехали домой", "Домой", "Проложи маршрут домой", "Отвези меня домой.")) assertEquals(t, NaviPlace(Place.HOME), of(t))
        for (t in listOf("Поехали на работу", "Проложи маршрут до работы")) assertEquals(t, NaviPlace(Place.WORK), of(t))
        for (t in listOf("Открой навигатор", "Включи навигатор", "Покажи карту", "Открой Яндекс навигатор")) assertEquals(t, NaviOpen, of(t))
    }

    /** «Поехали» без места — не повод открывать что попало. */
    @Test
    fun routeWithoutPlaceAsksWhere() {
        for (t in listOf("Проложи маршрут", "Поехали", "Построй маршрут до")) assertTrue(t, of(t) is Unknown)
        assertTrue((of("Проложи маршрут") as Unknown).hint.startsWith("Куда"))
        assertTrue(of("проспект") is Unknown)
    }

    @Test
    fun music() {
        for ((t, q) in listOf(
            "Включи мою волну" to "моя волна", "Включи рок" to "рок", "Включи рок музыку" to "рок", "Поставь джаз" to "джаз", "Включи классику" to "классика",
            "Поставь песню Группа крови" to "группа крови", "Поставь песню мне бы в небо" to "мне бы в небо", "Включи группу Кино" to "кино",
            "Найди песню Владимирский централ" to "владимирский централ", "Включи музыку" to "", "Включи что-нибудь" to "",
            "Включи плейлист для дороги" to "для дороги", "Включи песню Окна" to "окна", "Включи песню улица роз" to "улица роз",
            "Включи что-нибудь спокойное" to "спокойная музыка", "Включи музыку для сна" to "для сна", "Поставь песню группы Кино, пожалуйста" to "кино"
        )) assertEquals(t, Music(q), of(t))
    }

    @Test
    fun inNavigatorWins() {
        assertEquals(Music("", inNavi = true), of("Включи музыку в навигаторе"))
        assertEquals(Music("моя волна", inNavi = true), of("Включи мою волну в навигаторе"))
        assertEquals(Music("кино", inNavi = true), of("Включи песню кино в навигаторе"))
        val s = OwnVoiceSettings(music = "io.other.player")
        assertEquals("ru.yandex.yandexnavi", OwnVoiceSettings.musicPackage(s.music, true, "YandexMusicLite.KorenskoyR"))
        assertEquals("io.other.player", OwnVoiceSettings.musicPackage(s.music, false, "YandexMusicLite.KorenskoyR"))
        assertEquals("YandexMusicLite.KorenskoyR", OwnVoiceSettings.musicPackage("music", false, "YandexMusicLite.KorenskoyR"))
        assertEquals("ru.yandex.yandexnavi", OwnVoiceSettings.musicPackage("navi", false, "ru.yandex.music"))
    }

    @Test
    fun playback() {
        for ((t, m) in listOf(
            "Пауза" to Media.PAUSE, "Останови музыку" to Media.PAUSE, "Выключи музыку" to Media.PAUSE, "Поставь музыку на паузу" to Media.PAUSE,
            "Продолжи" to Media.PLAY, "Дальше" to Media.NEXT, "Следующая песня" to Media.NEXT, "Поставь следующую песню" to Media.NEXT,
            "Назад" to Media.PREVIOUS, "Предыдущий трек" to Media.PREVIOUS, "Громче" to Media.LOUDER, "Сделай музыку погромче" to Media.LOUDER,
            "Тише" to Media.QUIETER, "Убавь громкость" to Media.QUIETER
        )) assertEquals(t, Playback(m), of(t))
    }

    @Test
    fun carCommandNeedsTheWholePhrase() {
        for ((t, id) in listOf(
            "Открой окна" to "car.windows.open_all", "Закрой окна, пожалуйста." to "car.windows.close_all", "Подними стёкла" to "car.windows.close_all",
            "Закрой все окна" to "car.windows.close_all", "Открой люк" to "car.sunroof.open", "Закрой люк" to "car.sunroof.close",
            "Открой шторку" to "car.sunshade.open", "Закрыть шторку" to "car.sunshade.close"
        )) assertEquals(t, Car(id), of(t))
        for (t in listOf(
            "Приоткрой окна", "Открой окна наполовину", "Открой окна на 10 процентов", "Закрой окна кроме моего", "Не открывай окна", "Как закрыть окна",
            "Закрой люк и открой шторку", "Я закрываю окна", "Приоткрой люк", "Открой люк, если нет дождя", "Открой окно возле остановки"
        )) assertFalse(t, of(t) is Car)
        val known = VoiceCommandRegistry.all.map { it.id }.toSet()
        for (a in CommandBook.phrases.values) if (a is Car) assertTrue(a.id, a.id in known)
    }

    /** Всё, что открывает, требует вопроса; всё, что закрывает, — нет. */
    @Test
    fun openingIsConfirmed() {
        for (c in VoiceCommandRegistry.all) {
            assertEquals(c.id, if (".open" in c.id) VoiceRisk.CONFIRM else VoiceRisk.SAFE, c.risk)
            assertEquals(c.id, ".open" in c.id, VoiceCar.question(Car(c.id)) != null)
        }
        assertEquals("Точно открыть люк?", VoiceCar.question(Car("car.sunroof.open")))
    }

    @Test
    fun lockedThingsAreRefused() {
        for (t in listOf("Открой багажник", "Открой дверь", "Закрой двери", "Разблокируй двери", "Открой замок", "Открой капот", "Открой заднюю дверь"))
            assertEquals(t, Refuse(CommandBook.LOCKED), of(t))
        for (t in listOf("Включи фары", "Включи дворники", "Включи спортивный режим")) assertFalse(t, of(t) is Car || of(t) is Music)
        assertFalse("магазин, а не дверь машины", of("Найди магазин дверей") is Refuse)
    }

    @Test
    fun negationDoesNothing() {
        for (t in listOf("Не открывай окна", "Не закрывай окна", "Не включай музыку", "Музыку не включай", "Не надо", "Не открывая окна"))
            assertEquals(t, Refuse(CommandBook.NEGATED), of(t))
    }

    @Test
    fun comfort() {
        assertEquals(Comfort(Switch.AC, true), of("Включи кондиционер"))
        assertEquals(Comfort(Switch.SEAT_HEAT, false), of("Выключи подогрев сиденья"))
        assertEquals(Comfort(Switch.WHEEL_HEAT, true), of("Включи подогрев руля"))
        assertEquals(Comfort(Switch.REAR_GLASS, true), of("Включи обогрев заднего стекла"))
        assertEquals(TempStep(1.0), of("Сделай теплее"))
        assertEquals(Temp(22.0), of("Поставь температуру двадцать два градуса"))
        assertEquals(Temp(21.0), of("Сделай двадцать один градус"))
        assertTrue(of("Включи массаж сиденья") is Refuse)
    }

    /** Мусор, тишина и обрывки не делают ничего. */
    @Test
    fun garbageDoesNothing() {
        for (t in listOf(
            "", " ", "а", "та", "ну", "[unk]", "Какая завтра погода", "Расскажи анекдот", "Привет", "Любимый фильм", "Покажи картинку", "Попробуй ещё",
            "от кого окна", "колю", "громкость", "закажи люк", "вам чем", "включи", "поставь", "открой", "закрой", "проложи",
            "и тогда он мне говорит что надо было ехать совсем по другой дороге а я ему"
        )) assertTrue("$t → ${of(t)}", of(t) is Unknown || of(t) is Refuse)
    }
}
