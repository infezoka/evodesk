package com.evolute.evodeck.feature

/** Тип карточки: тумблер (on/off через apply-скрипт), действие-кнопка, или «в разработке». */
enum class Kind { TOGGLE, ACTION, SOON }

/** Риск функции по ARCHITECTURE §3: SAFE — без диалога, CAUTION — обычный, ADVANCED — усиленный. */
enum class Risk { SAFE, CAUTION, ADVANCED }

/**
 * Описание функции EvoDeck.
 * Для TOGGLE: [script] + [onArgs]/[offArgs] — что реально дёргается на ГУ.
 * Для ACTION: обработчик по [id] в DashboardActivity.
 * [requires] и [rollback] — декларативные предусловия и откат для будущего Capability-реестра.
 */
data class Feature(
    val id: String,
    val section: String,
    val title: String,
    val subtitle: String,
    val kind: Kind,
    val script: String = "",
    val onArgs: List<String> = emptyList(),
    val offArgs: List<String> = emptyList(),
    val risk: Risk = Risk.SAFE,
    val requires: List<String> = emptyList(),
    val rollback: String = ""
)

object FeatureCatalog {

    const val S_PROGRAMS = "Программы"
    const val S_SERVICE = "Обслуживание"
    const val S_SOUND = "Звук и голос"
    const val S_CLUSTER = "Приборка и экран"
    const val S_CAR = "Машина"
    const val S_DATA = "Автоматизация"

    val sections = listOf(S_PROGRAMS, S_SERVICE, S_SOUND, S_CLUSTER, S_CAR, S_DATA)

    /** id тумблера camrest (камеры на ACC off); его же читает страховка [com.evolute.evodeck.core.power.CamRestFailsafe]. */
    const val ACC_CAMREST = "acc_camrest"

    private fun tgl(id: String, section: String, title: String, sub: String,
                    script: String, on: List<String>, off: List<String>,
                    risk: Risk = Risk.SAFE, requires: List<String> = emptyList(),
                    rollback: String = "") =
        Feature(id, section, title, sub, Kind.TOGGLE, script, on, off, risk, requires, rollback)

    private fun act(id: String, section: String, title: String, sub: String,
                    risk: Risk = Risk.SAFE, requires: List<String> = emptyList(),
                    rollback: String = "") =
        Feature(id, section, title, sub, Kind.ACTION, risk = risk, requires = requires, rollback = rollback)

    private fun soon(id: String, section: String, title: String, sub: String) =
        Feature(id, section, title, sub, Kind.SOON)

    val features = listOf(
        // ---------------------------------------------------------- Программы
        act("apk_install", S_PROGRAMS, "Установка APK с флешки", "Любые приложения для Android"),
        tgl(com.evolute.evodeck.core.InstallAutoGrant.FEATURE_ID, S_PROGRAMS,
            "Автоматически разрешать обновления",
            "Выдаёт сторонним приложениям право ставить свои обновления (uid ≥ 10000). Системные и запрещённые вами не трогает",
            "", emptyList(), emptyList(), risk = Risk.CAUTION,
            rollback = "выключить тумблер; уже выданные разрешения остаются"),
        act("app_restart", S_PROGRAMS, "Перезапуск приложений",
            "Закрыть и открыть заново любое стороннее приложение (кроме Навигатора и стандартных)"),
        act("catalog", S_PROGRAMS, "Каталог приложений", "Пользовательские каталоги: версии, описания, обновления"),
        // Клиентская настройка (без скрипта): Applier сохраняет её в SelfLaunch. По умолчанию вкл.
        tgl("self_launch", S_PROGRAMS, "Открывать EvoDeck после загрузки",
            "Главный экран сам появится после старта ГУ", "", emptyList(), emptyList()),
        tgl(com.evolute.evodeck.core.fullscreen.EvoFullscreen.FEATURE_ID, S_PROGRAMS,
            "Полный экран EvoDeck",
            "Скрыть верхнюю/нижнюю полосы и системные панели; EvoDeck на весь экран",
            "", emptyList(), emptyList(),
            risk = Risk.CAUTION, requires = listOf("root ADB"),
            rollback = "выключить тумблер"),
        act("app_autostart", S_PROGRAMS, "Автозапуск приложений", "Запуск после загрузки ГУ",
            risk = Risk.CAUTION, requires = listOf("root ADB"), rollback = "убрать пакеты из списка"),
        act("app_permissions", S_PROGRAMS, "Разрешения приложениям", "Выдать все разрешения пакету",
            risk = Risk.CAUTION, requires = listOf("root ADB"), rollback = "отозвать разрешения вручную"),
        act("navi_camera", S_PROGRAMS, "Камеры Навигатора", "Радар и ограничение на главный/приборку",
            risk = Risk.SAFE),

        // ------------------------------------------------------- Обслуживание
        // Функции каталога — все на агентах и скриптах EvoDeck.
        act("weather_location", S_SERVICE, "Погода: координаты",
            "Широта и долгота для карточки", risk = Risk.SAFE),
        tgl(com.evolute.evodeck.core.modem.ModemStore.FEATURE_ID, S_SERVICE,
            "USB-модем",
            "Интернет через USB-модем 2G/3G/4G/LTE, резервный канал",
            com.evolute.evodeck.core.modem.ModemController.APPLY_SCRIPT, listOf("on"), listOf("off"),
            risk = Risk.CAUTION, requires = listOf("root ADB"),
            rollback = "evo-modem-apply.sh off"),
        act(com.evolute.evodeck.core.modem.ModemStore.SETTINGS_ID, S_SERVICE,
            "Настройки USB-модема",
            "APN, логин/пароль, дозвон, тип модема, статус"),
        act(com.evolute.evodeck.core.modem.ModemStore.MESSAGES_ID, S_SERVICE,
            "СМС и USSD",
            "Входящие/исходящие SMS, USSD-запросы и ответы"),
        // Обход холодного старта ГУ на каждом ACC off: вендорный EVS/AIS не замерзает
        // (docs/COLD-REBOOT-DIAGNOSIS.md, «Обход без дилера»). По умолчанию выкл.
        tgl(ACC_CAMREST, S_SERVICE, "Сон без перезагрузки",
            "При ACC off гасит камеры (EVS, регистратор, 360°), при включении поднимает",
            "evo-camrest.sh", listOf("start"), listOf("stop"),
            risk = Risk.CAUTION, requires = listOf("root ADB"), rollback = "evo-camrest.sh stop"),
        tgl(com.evolute.evodeck.core.ScriptLogs.FEATURE_ID, S_SERVICE,
            "Подробные логи скриптов",
            "Диагностический режим: писать логи apply-скриптов (частая запись на флэш)",
            "", emptyList(), emptyList(), risk = Risk.CAUTION,
            rollback = "выключить тумблер"),
        tgl(com.evolute.evodeck.core.InstallAllowBridge.FEATURE_ID, S_SERVICE,
            "Установка APK (неизвестные источники)",
            "Сторонние установщики: конфиг установщика через bind-mount",
            com.evolute.evodeck.core.InstallAllowBridge.SCRIPT, listOf("on"), listOf("off"),
            risk = Risk.CAUTION, requires = listOf("root ADB"),
            rollback = "evo-installallow-apply.sh off"),
        tgl(com.evolute.evodeck.core.LogFixBridge.FEATURE_ID, S_SERVICE,
            "Фиксы прошивки: логи",
            "Кольцо logd 2 МБ, без спама Навигатора/Huawei Maps, стоп заводской отладки (tcpdump/systemlogserver)",
            com.evolute.evodeck.core.LogFixBridge.SCRIPT, listOf("on"), listOf("off"),
            risk = Risk.SAFE, requires = listOf("root ADB"),
            rollback = "evo-logfix-apply.sh off"),
        act("backup", S_SERVICE, "Бэкап приложений", "Сохранить APK любого приложения на флешку"),
        act("diagnostics", S_SERVICE, "Диагностика (bundle)", "Экран + окна + питание + логи"),
        act("adb_console", S_SERVICE, "ADB консоль", "Выполнить команду на устройстве",
            risk = Risk.ADVANCED, requires = listOf("root ADB"), rollback = "нет, команда пользователя"),
        act("security", S_SERVICE, "Безопасность", "Внешний API и токен",
            risk = Risk.CAUTION, requires = listOf("root ADB"), rollback = "выключить API"),
        act("logs", S_SERVICE, "Логи", "Журнал событий и последний сбой"),
        act("thanks", S_SERVICE, "Поддержать проект", "Спасибо автору через CloudTips"),

        // ------------------------------------------------------ Звук и голос
        act("voice_router", S_SOUND, "Голос EvoDeck",
            "Свой помощник на кнопке 231 без Sera: маршруты, музыка, окна, климат. Модель, микрофон, проверка"),
        act("voice_bridge", S_SOUND, "Голосовой мост (Home Assistant)",
            "Алиса → машина: личный сайт и HA, только безопасные команды"),
        act("volume_settings", S_SOUND, "Громкость системных звуков",
            "Уведомления, поворотники, касания, замки. Здесь же — какие голосовые подсказки глушить"),
        tgl(com.evolute.evodeck.core.avas.AvasBridge.FEATURE_ID, S_SOUND, "Отключить звук AVAS",
            "Тихий ход без предупреждающего сигнала пешеходам",
            com.evolute.evodeck.core.avas.AvasBridge.SCRIPT, listOf("on"), listOf("off"),
            risk = Risk.ADVANCED, requires = listOf("root ADB"),
            rollback = "evo-avas-apply.sh off"),
        // Нативный ptrace-хук в звонилке (docs/DIAL-PLUS.md): первый звонок сразу с «+», без сброса.
        tgl(com.evolute.evodeck.core.dialplus.DialPlus.FEATURE_ID, S_SOUND, "Плюс в номерах (Bluetooth)",
            "Восстановить ведущий «+»",
            com.evolute.evodeck.core.dialplus.DialPlus.SCRIPT, emptyList(), emptyList(),
            risk = Risk.CAUTION, requires = listOf("root ADB"), rollback = "выключить тумблер"),
        // Снимает всё, что ставят три тумблера ниже (VoiceReturn); чужие запреты не трогает.
        act(com.evolute.evodeck.core.VoiceReturn.ACTION_ID, S_SOUND, com.evolute.evodeck.core.VoiceReturn.TITLE,
            "Снять всё глушение EvoDeck: ассистент и подсказки машины. Покажет, что вернулось",
            requires = listOf("root ADB")),
        // Нативно: AppOps PLAY_AUDIO=ignore для голосового ассистента (docs/MUTE-VOICE.md).
        // Скрипта нет — обрабатывает Applier (MuteVoiceBridge). По умолчанию выкл.
        tgl(com.evolute.evodeck.core.MuteVoiceBridge.FEATURE_ID, S_SOUND, "Глушить голос штатного ассистента",
            "Только ответы ассистента (Sera). Навигатор, Алиса, подсказки и предупреждения машины остаются",
            "", emptyList(), emptyList(),
            risk = Risk.CAUTION, requires = listOf("root ADB"),
            rollback = "выключить тумблер: режим AppOps вернётся и проверится сам"),
        // Без requires: пока глушение выключено, это только настройка. По умолчанию вкл. (MuteVoiceBridge.init).
        tgl(com.evolute.evodeck.core.MuteVoiceBridge.KEEP_ID, S_SOUND, "Не глушить выбранный ассистент",
            "Штатный ассистент, выбранный в «Куда голос с руля», звучит и при включённом глушении",
            "", emptyList(), emptyList(), rollback = "выключить тумблер"),
        // В списке есть предупреждения безопасности: по умолчанию выкл. (docs/MUTE-VOICE.md, CarVoiceBridge).
        // id прежнего «Не предупреждать голосом о двери»: его состояние переходит сюда вместе с выбором «дверь и фары».
        tgl(com.evolute.evodeck.core.CarVoiceBridge.FEATURE_ID, S_SOUND, "Глушить только подсказки машины (ADAS, AVM)",
            "Фразы машины, а не ассистента. Предупреждения («возьмите управление») — только с подтверждением. Список — в «Громкость системных звуков»",
            "", emptyList(), emptyList(),
            risk = Risk.ADVANCED, requires = listOf("root ADB"), rollback = "выключить тумблер"),

        // -------------------------------------------------- Приборка и экран
        // Перенесено на слой приборки EvoDeck; старые старые тумблеры удалены.
        // Темы Android-слоя приборки EvoDeck (фон, панель, акценты); QNX/.kzb не трогаются.
        act("cluster_skin", S_CLUSTER, "Темы приборки", "Палитра слоя EvoDeck: космос, сияние, закат, графит",
            rollback = "выбрать «Космос»"),
        // Обложка штатной карточки media.listen (source 90): штатная карточка показывает
        // название/исполнителя/обложку активного локального плеера через нативный хук.
        // Скрипта нет — Applier → CoverBridge; по умолчанию вкл.
        tgl(com.evolute.evodeck.core.CoverBridge.FEATURE_ID, S_CLUSTER, "Обложка трека на приборке",
            "Штатная карточка media.listen: штатная / EvoDeck / скрыта",
            "", emptyList(), emptyList(),
            rollback = "выключить тумблер"),

        // ------------------------------------------------------------- Машина
        // Нативно: помощник EvoKeys (native/src/EvoKeys.java в evo.dex) слушает вендорский
        // input_policy (сцена 507 — монитор, 525 — перехват 85/87/88) и шлёт жесты broadcast'ом
        // в WheelKeyService (docs/WHEEL-KEYS.md §9-10).
        tgl("wheel_remap", S_CAR, "Перехват кнопок руля",
            "Голос → Алиса/ассистент, медиа; помощник EvoKeys",
            "evo-keys-apply.sh", listOf("on"), listOf("off"),
            risk = Risk.CAUTION, requires = listOf("root ADB", "com.core.system.service"),
            rollback = "evo-keys-apply.sh off"),
        act("wheel_voice_target", S_CAR, "Куда голос с руля",
            "Системный ассистент, Алиса, Алиса в Навигаторе или другой помощник"),
        act("wheel_keys", S_CAR, "Назначения кнопок руля",
            "Одно, двойное и долгое нажатие: медиа, голос, климат, экраны"),
        act("fog_brake", S_CAR, "Стоп-сигнал из задних ПТФ",
            "Рекуперация → задний противотуманный фонарь",
            risk = Risk.ADVANCED, requires = listOf("FogBrake", "12 В", "CAN"),
            rollback = "выключить FogBrake"),
        act("climate_cal", S_CAR, "Калибровка датчика климата",
            "Сдвиг показаний температуры в салоне",
            risk = Risk.CAUTION, requires = listOf("Climate API"), rollback = "сдвиг 0"),
        act("seat_cards", S_CAR, "Сиденья: подогрев и вентиляция",
            "Карточки на главном экране, уровни 0…3",
            risk = Risk.SAFE),

        // ------------------------------------------------------ Автоматизация
        act("scenes", S_DATA, "Сценарии", "Автоматизация «если — то»"),
        act("trip_upload", S_DATA, "Загрузка статистики на сервер",
            "Куда отправлять CSV поездок: HA или внешний сервер; иначе копится локально")
    )

    fun bySection(section: String): List<Feature> = features.filter { it.section == section }
    fun byId(id: String): Feature? = features.firstOrNull { it.id == id }

    /** id фичи -> (файл статуса в apply/, значение, означающее «включено»). */
    val statusMap: Map<String, Pair<String, String>> = mapOf(
        ACC_CAMREST to ("status-acc_camrest" to "on"),
        com.evolute.evodeck.core.avas.AvasBridge.FEATURE_ID to ("status-avas_mute" to "on"),
        com.evolute.evodeck.core.InstallAllowBridge.FEATURE_ID to ("status-install_allow" to "on"),
        // dial_plus здесь нет намеренно: status-dial_plus переживает ребут, а хук — нет. Экран показывал
        // «вкл», когда настройка была выключена и сторож не работал.
        "wheel_remap" to ("status-evo_keys" to "on"),
        com.evolute.evodeck.core.modem.ModemStore.FEATURE_ID to ("status-modem" to "on")
    )
}
