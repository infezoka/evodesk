package com.evolute.evodeck.core.navi.car

/**
 * Итог проверки «отдаст ли Навигатор карту для приборки» ([NaviMapProbe]). Чистая логика, проверяется на JVM.
 * Названия улиц живут только на экране: в файл для разработчика пишется, пришли они или нет ([file]).
 */
data class NaviMapReport(
    /** Версия Навигатора; null — не установлен. */
    val navigator: String? = null,
    /** Служба Android for Cars найдена, и она умеет приборку. */
    val service: String? = null,
    val cluster: Boolean = false,
    /** Уровни API, которые назвал Навигатор: «1…7». */
    val api: String? = null,
    val refusal: Refusal? = null,
    val surfaceAsked: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val frames: Int = 0,
    /** В кадре есть рисунок, а не сплошной цвет. */
    val picture: Boolean = false,
    val template: String? = null,
    val trip: Trip? = null,
    /** Какие службы хоста он просил; неизвестные — со знаком «?». */
    val asked: Set<String> = emptySet(),
    val steps: List<String> = emptyList()
) {
    /** [step] — на чём остановились. [unknownHost] — Навигатор не признал EvoDeck. */
    data class Refusal(val step: String, val reason: String, val unknownHost: Boolean)

    data class Trip(
        val maneuver: String? = null,
        val distance: String? = null,
        val road: String? = null,
        val lanes: Int = 0,
        val arrival: String? = null,
        val remaining: String? = null
    ) {
        val isEmpty: Boolean get() = this == Trip()

        /** Новые поля важнее, пустые не затирают прежние: манёвр и прибытие приходят разными путями. */
        fun plus(o: Trip) = Trip(
            o.maneuver ?: maneuver, o.distance ?: distance, o.road ?: road, maxOf(o.lanes, lanes), o.arrival ?: arrival, o.remaining ?: remaining
        )
    }

    val gotMap: Boolean get() = frames > 0 && picture

    val verdict: String
        get() = when {
            navigator == null -> "Яндекс Навигатор не установлен"
            service == null -> "В этой версии Навигатора нет службы Android for Cars"
            refusal?.unknownHost == true ->
                "Навигатор не пустил EvoDeck: карту он отдаёт только известным ему программам. Свою большую карту так не получить"
            refusal != null -> "Навигатор остановился на шаге «${refusal.step}»: ${refusal.reason}"
            !surfaceAsked -> "Навигатор ответил, но карту не запросил. Проверьте вход в аккаунт, Плюс и интернет, потом повторите"
            frames == 0 -> "Навигатор взял окно для карты, но ничего в нём не нарисовал"
            !picture -> "Навигатор рисует, но кадр пустой: $width×$height, кадров $frames"
            else -> "Навигатор отдал карту $width×$height"
        }

    /** Строка о манёвре; null — до карты не дошло и говорить не о чем. */
    fun tripLine(withRoad: Boolean): String? {
        if (refusal != null || !surfaceAsked) return null
        val t = trip?.takeUnless { it.isEmpty } ?: return "Манёвр не пришёл. Если маршрут не построен, постройте его и повторите"
        fun yes(v: String?) = if (v == null) "нет" else "есть"
        return listOf(
            "манёвр: ${t.maneuver ?: "нет"}",
            "до него: ${t.distance ?: "нет"}",
            "улица: ${if (withRoad) t.road ?: "нет" else yes(t.road)}",
            "полосы: ${if (t.lanes > 0) t.lanes.toString() else "нет"}",
            "прибытие: ${if (withRoad) t.arrival ?: "нет" else yes(t.arrival)}",
            "осталось: ${t.remaining ?: "нет"}"
        ).joinToString(" · ")
    }

    /** Для пакета логов: без улиц и времени прибытия. */
    fun file(at: String, app: String): String = buildList {
        add("$at EvoDeck $app")
        add("итог: $verdict")
        add("Навигатор: ${navigator ?: "нет"}; служба: ${service ?: "нет"}; приборка: ${if (cluster) "да" else "не заявлена"}; API: ${api ?: "?"}")
        add("кадров: $frames; рисунок: ${if (picture) "да" else "нет"}; шаблон: ${template ?: "нет"}")
        tripLine(withRoad = false)?.let(::add)
        if (asked.isNotEmpty()) add("просил: ${asked.joinToString()}")
        addAll(steps)
    }.joinToString("\n", postfix = "\n")

    companion object {
        /** Почему проверку сейчас не начать; null — можно. */
        fun busyReason(speedKmh: Int?): String? =
            if ((speedKmh ?: 0) > 0) "Остановитесь: проверка идёт до минуты и отвлекает" else null

        /** Библиотека Навигатора отвечает незнакомому хосту IllegalArgumentException «Unknown host '…'». */
        fun isUnknownHost(trace: String?, security: Boolean): Boolean = security || trace?.contains("Unknown host", ignoreCase = true) == true

        /** Первая строка ошибки, без имён классов и хвоста стека. */
        fun reason(trace: String?): String =
            trace?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.substringAfter("Exception: ")?.take(160) ?: "причина не названа"

        /** Коды `Maneuver.TYPE_*` библиотеки androidx.car.app. */
        fun maneuver(type: Int): String = when (type) {
            1 -> "начало пути"
            2, 36 -> "прямо"
            3 -> "держитесь левее"
            4 -> "держитесь правее"
            5 -> "плавно налево"
            6 -> "плавно направо"
            7 -> "налево"
            8 -> "направо"
            9 -> "резко налево"
            10 -> "резко направо"
            11, 12 -> "разворот"
            in 13..20 -> "въезд на трассу"
            in 21..24 -> "съезд с трассы"
            25 -> "левее на развилке"
            26 -> "правее на развилке"
            in 27..29 -> "слияние"
            in 30..35, in 43..46 -> "круговое движение"
            37, 38, in 47..50 -> "паром"
            in 39..42 -> "прибытие"
            else -> "код $type"
        }

        /** Сплошная заливка — не карта. [colors] — разных цветов среди проб кадра. */
        fun isPicture(colors: Int): Boolean = colors >= 8
    }
}
