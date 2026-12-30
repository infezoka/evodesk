package com.evolute.evodeck.ui.home

/** Шаблоны «Добавить виджет → Виджеты EvoDeck» (без Compose, проверяется на JVM). */
internal object HomeCatalog {

    /** Название общей карточки сидений и руля в каталоге; им же подписана новая карточка. */
    const val COMFORT_LABEL = "Комфорт"
    const val COMFORT_HINT = "Подогрев 4 сидений и руля, обдув"

    /** Порядок = порядок плиток в ленте. */
    val templates: List<HomeWidget> = listOf(
        HomeWidget("car", WidgetKind.STATUS, "Автомобиль", "Заряд, запас, 12 В", "◈", null, 0, 0, 4, 2),
        HomeWidget("media", WidgetKind.MEDIA, "Медиа", "Что играет", "♪", null, 0, 0, 4, 2),
        HomeWidget("climate", WidgetKind.CLIMATE, "Климат", "Температура и режим", "❄", null, 0, 0, 4, 2),
        // Все 4 сиденья и обогрев руля в одной карточке. Держать в начале: лента
        // прокручивается вбок, дальше шестой плитки её без прокрутки не видно.
        HomeWidget("seats", WidgetKind.SEATS, COMFORT_LABEL, COMFORT_HINT, "♨", null, 0, 0, 4, 3),
        HomeWidget("battery", WidgetKind.BATTERY, "Батарея", "Заряд, температура, запас", "◈", null, 0, 0, 4, 2),
        HomeWidget("doors", WidgetKind.DOORS, "Двери", "Двери, багажник, замок", "▣", null, 0, 0, 4, 2),
        HomeWidget("weather", WidgetKind.WEATHER, "Погода", "Температура и ветер", "☁", null, 0, 0, 3, 2),
        HomeWidget("quick", WidgetKind.QUICK, "Быстрые тумблеры", "Wi-Fi, BT, ADB, яркость, затемнение", "⚙", null, 0, 0, 4, 2),
        HomeWidget("trip", WidgetKind.TRIP, "Поездка", "Пробег, расход, рекуперация", "↗", null, 0, 0, 4, 2),
        HomeWidget("range", WidgetKind.RANGE, "Запас хода", "EV, топливо, суммарный", "⛽", null, 0, 0, 3, 2),
        HomeWidget("charge", WidgetKind.CHARGE, "Зарядка", "Остаток времени и мощность", "⚡", null, 0, 0, 3, 2),
        HomeWidget("tires", WidgetKind.TIRES, "Шины", "Давление и температура", "◎", null, 0, 0, 3, 2),
        HomeWidget("brake", WidgetKind.BRAKE, "Педаль тормоза", "Нажата / свободна · 0x21400143", "◉", null, 0, 0, 2, 2),
        HomeWidget("camera", WidgetKind.CAMERA, "Камеры Навигатора", "Радар, ограничение, дистанция", "!", null, 0, 0, 4, 2),
        HomeWidget("favorites", WidgetKind.FAVORITES, "Быстрый запуск", "Любимые приложения", "▦", null, 0, 0, 4, 2),
        HomeWidget("folder", WidgetKind.FOLDER, "Папка", "Группа приложений", "▦", null, 0, 0, 3, 2),
        HomeWidget("seat_fl", WidgetKind.SEAT, "Сиденье водителя", "Подогрев и вентиляция", "♨", null, 0, 0, 4, 2),
        HomeWidget("seat_fr", WidgetKind.SEAT, "Сиденье пассажира", "Подогрев и вентиляция", "♨", null, 0, 0, 4, 2),
        HomeWidget("seat_rl", WidgetKind.SEAT, "Заднее левое", "Подогрев и вентиляция", "♨", null, 0, 0, 3, 2),
        HomeWidget("seat_rr", WidgetKind.SEAT, "Заднее правое", "Подогрев и вентиляция", "♨", null, 0, 0, 3, 2),
        HomeWidget("fog", WidgetKind.FOG, "Стоп-сигнал из ПТФ", "Рекуперация → задние ПТФ", "☀", null, 0, 0, 4, 2),
        HomeWidget("volume", WidgetKind.VOLUME, "Громкость", "Уведомления и поворотники", "♪", null, 0, 0, 3, 2),
        // «Автозапуск» убран: обработчика нет, тап ничего не делал. Старые карточки
        // с id "autostart" переносит LayoutStore.ensureFog.
    )

    /**
     * Карточка уже на экране, вторую из каталога не добавляем. Только «Комфорт»: он управляет
     * всеми сиденьями и рулём сразу. Сверка по типу, а не по id: бывшая карточка «Обогрев
     * руля» и копии имеют другой id. Остальные шаблоны, как и раньше, можно ставить повторно.
     */
    fun alreadyPlaced(existing: List<HomeWidget>, template: HomeWidget): Boolean =
        template.kind == WidgetKind.SEATS && existing.any { it.kind == WidgetKind.SEATS }
}
