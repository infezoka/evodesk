package com.evolute.evodeck.core.trip

/**
 * Что показать на экране «Статистика» и в карточке «Поездка».
 *
 * Запись идёт и на стоянке (климат/зарядка), поэтому последний файл часто
 * оказывается сессией с нулевым пробегом. В этом случае показываем последнюю
 * поездку с движением, а текущую сессию — отдельной строкой.
 *
 * Чистая функция без Android: покрыта `TripCoreTest`.
 */
object TripPicker {
    /** Порог «поездка была»: меньше — считаем стоянкой. */
    const val MOVED_KM = 0.5

    /** Либо машина уже ехала хотя бы столько (первая сотня метров новой поездки). */
    const val MOVED_MS = 5_000L

    /** Для «едет» по времени нужен хоть минимальный пробег, иначе перестановка на 5 м — «поездка». */
    const val MIN_MOVING_KM = 0.05

    enum class Kind {
        /** Идёт запись, поездка уже с движением. */
        LIVE,

        /** Запись с нулевым пробегом: стоянка/зарядка. */
        PARKED,

        /** Показываем прошлую поездку (текущая запись — стоянка или её нет). */
        LAST,

        /** Данных нет вообще. */
        NONE
    }

    /**
     * @param stats что рисовать
     * @param kind как подписать
     * @param current текущая сессия, если показываем вместо неё прошлую поездку
     */
    data class Pick(val stats: TripStats?, val kind: Kind, val current: TripStats? = null)

    fun isMoved(s: TripStats?): Boolean =
        s != null && (s.distanceKm >= MOVED_KM ||
            (s.movingMs >= MOVED_MS && s.distanceKm >= MIN_MOVING_KM))

    /** Настоящая поездка для истории: перестановка на 5–10 м не должна скрывать прошлую. */
    fun isTrip(s: TripStats?): Boolean = s != null && s.distanceKm >= MOVED_KM

    private fun sameTrip(a: TripStats, b: TripStats): Boolean =
        a.startWall > 0L && a.startWall == b.startWall

    /**
     * @param current текущая/последняя запись (локальный аккумулятор или свежий `live.stats`)
     * @param lastMoved последняя поездка с движением из истории
     * @param lastAny последняя запись из истории (если `current` нет)
     */
    fun pick(current: TripStats?, lastMoved: TripStats?, lastAny: TripStats?): Pick {
        if (current != null) {
            if (isMoved(current)) return Pick(current, Kind.LIVE)
            if (lastMoved != null && !sameTrip(lastMoved, current)) {
                return Pick(lastMoved, Kind.LAST, current)
            }
            return Pick(current, Kind.PARKED)
        }
        if (lastMoved != null) return Pick(lastMoved, Kind.LAST)
        if (lastAny != null) return Pick(lastAny, Kind.PARKED)
        return Pick(null, Kind.NONE)
    }
}
