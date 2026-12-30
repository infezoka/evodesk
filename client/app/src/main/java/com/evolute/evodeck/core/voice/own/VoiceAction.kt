package com.evolute.evodeck.core.voice.own

/** Что сделать по фразе. Помощник прошивки здесь не участвует ни в одной ветке. */
sealed interface VoiceAction {

    /** Поиск или маршрут в Яндекс Навигаторе. [route] — просили ехать, а не найти. */
    data class Navi(val query: String, val route: Boolean) : VoiceAction

    enum class Place(val title: String, val words: Set<String>) {
        HOME("домой", setOf("дом", "домой")),
        WORK("на работу", setOf("работа", "на работу"))
    }

    data class NaviPlace(val place: Place) : VoiceAction
    object NaviOpen : VoiceAction

    /** [query] пусто — просто включить; [inNavi] — сказано «в навигаторе», настройка не важна. */
    data class Music(val query: String, val inNavi: Boolean = false) : VoiceAction

    enum class Media(val title: String) {
        PAUSE("пауза"), PLAY("продолжить"), NEXT("следующий трек"), PREVIOUS("предыдущий трек"), LOUDER("громче"), QUIETER("тише")
    }

    data class Playback(val what: Media) : VoiceAction

    /** Окна, люк, шторка: id из `VoiceCommandRegistry`. */
    data class Car(val id: String) : VoiceAction

    enum class Switch(val title: String) {
        AC("кондиционер"), REAR_GLASS("обогрев заднего стекла"), FRONT_GLASS("обдув лобового стекла"),
        SEAT_HEAT("подогрев сиденья водителя"), SEAT_VENT("вентиляция сиденья водителя"), WHEEL_HEAT("обогрев руля")
    }

    data class Comfort(val what: Switch, val on: Boolean) : VoiceAction
    /** Изменить уставку на столько градусов. */
    data class TempStep(val delta: Double) : VoiceAction
    data class Temp(val celsius: Double) : VoiceAction

    /** Поняли, но не делаем: замки, багажник, «приоткрой», «не открывай». */
    data class Refuse(val reason: String) : VoiceAction
    data class Unknown(val hint: String = HINT) : VoiceAction

    companion object {
        const val HINT = "Не понял. Скажите, например: «поехали домой», «включи рок», «закрой окна»"
    }
}

/** Вид действия для журнала и диагностики: без текста фразы, адреса и названия песни. */
val VoiceAction.kind: String
    get() = when (this) {
        is VoiceAction.Navi -> if (route) "навигатор: маршрут" else "навигатор: поиск"
        is VoiceAction.NaviPlace -> "навигатор: ${place.title}"
        VoiceAction.NaviOpen -> "навигатор: открыть"
        is VoiceAction.Music -> "музыка" + (if (inNavi) " в навигаторе" else "") + if (query.isEmpty()) "" else ": поиск"
        is VoiceAction.Playback -> "плеер: ${what.title}"
        is VoiceAction.Car -> "машина: $id"
        is VoiceAction.Comfort -> "климат: ${what.title} ${if (on) "вкл" else "выкл"}"
        is VoiceAction.TempStep -> "климат: ${if (delta > 0) "теплее" else "холоднее"}"
        is VoiceAction.Temp -> "климат: температура"
        is VoiceAction.Refuse -> "отказ"
        is VoiceAction.Unknown -> "не понял"
    }
