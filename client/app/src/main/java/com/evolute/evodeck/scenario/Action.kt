package com.evolute.evodeck.scenario

/** Команда медиаплееру. */
enum class MediaCommand { PLAY, PAUSE, PLAY_PAUSE, NEXT, PREV, STOP }

/** Действие правила. Само ядро ничего не выполняет — исполнение делегируется [ActionSink]. */
sealed interface Action {

    /** Записать значение в сигнал; допустимо только для writable-сигнала из белого списка. */
    data class SetSignal(val signal: String, val value: Double) : Action

    /**
     * Запустить приложения по имени пакета. В шаге может быть несколько пакетов:
     * сценарий «запуск приложений» открывает их подряд в выбранном порядке.
     */
    data class LaunchApp(val packages: List<String>) : Action {
        /** Один пакет — старые правила и ручной ввод. */
        constructor(pkg: String) : this(listOf(pkg))
    }

    /** Команда медиа. */
    data class Media(val command: MediaCommand) : Action

    /** Показать уведомление. */
    data class Notify(val text: String) : Action

    /** Включить/выключить возможность (feature/capability) EvoDeck по id. */
    data class Capability(val id: String, val on: Boolean) : Action

    /**
     * Функция автомобиля из [ScenarioFeatures]: климат, сиденья, окна, режимы.
     * [feature] — id из каталога, [value] — значение параметра (уровень/температура/0-1).
     * [durationMs] > 0 — включить на время: через [durationMs] рантайм возвращает функцию
     * в «выкл» ([ScenarioFeatures.revertValue], [FeatureReverts]); 0 — бессрочно.
     * [until] — выключить, когда условие станет истинным («в салоне 26 °C и теплее»). Работает
     * вместе с [durationMs] или само по себе: само правило умеет только включать, и без [until]
     * подогрев, включённый по «холоднее 18 °C», оставался включённым до ручного выключения.
     */
    data class Feature(
        val feature: String,
        val value: Double,
        val durationMs: Long = 0L,
        val until: Condition? = null
    ) : Action

    /** Вызвать штатного голосового помощника машины ([com.evolute.evodeck.core.assist.AssistLaunch]). */
    object Assistant : Action

    /** Открыть поиск в Яндекс Музыке; поиска нет — приложение, причина в журнале. */
    object SearchYandexMusic : Action

    /** Пауза перед следующими действиями правила. */
    data class Wait(val ms: Long) : Action
}

/** Краткое описание действия для журнала и результата tick(). */
fun Action.describe(): String = when (this) {
    is Action.SetSignal -> "SetSignal($signal=$value)"
    is Action.LaunchApp -> "LaunchApp(${packages.joinToString("+")})"
    is Action.Media -> "Media($command)"
    is Action.Notify -> "Notify($text)"
    is Action.Capability -> "Capability($id=${if (on) "on" else "off"})"
    is Action.Feature -> "Feature($feature=$value" + (if (durationMs > 0) ", ${durationMs / 1000}s" else "") +
        (until?.let { ", until ${it.signals().joinToString("+")}" } ?: "") + ")"
    is Action.Assistant -> "Assistant"
    is Action.SearchYandexMusic -> "SearchYandexMusic"
    is Action.Wait -> "Wait(${ms}ms)"
}

/**
 * Исполнитель действий; реализуется Android-обвязкой.
 * Возвращает true, если действие выполнено.
 */
fun interface ActionSink {
    fun execute(ruleId: String, action: Action): Boolean

    /**
     * Пояснение к последнему [execute] в этом потоке: причина отказа («непроверенная команда
     * выключена», «климат не разрешён владельцем») или заметка об успехе («люк уже закрыт»).
     * Раньше причина была только в журнале, а карточка/проверка писали голое «не выполнено».
     */
    fun lastDetail(): String? = null

    companion object {
        /** Ничего не делает и считает действие выполненным (для тестов и сухого прогона). */
        val DRY_RUN = ActionSink { _, _ -> true }
    }
}
