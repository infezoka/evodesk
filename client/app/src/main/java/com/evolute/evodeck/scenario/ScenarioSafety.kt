package com.evolute.evodeck.scenario

import android.content.Context

/**
 * Разрешение на непроверенные команды сценариев.
 *
 * Функции каталога с [FeatureAvailability.CANDIDATE] (подогрев/вентиляция сидений,
 * окна, режимы) в прошивке есть и помечены доступными для записи, но их поведение
 * на машине не подтверждено. По умолчанию такие действия не выполняются — только
 * пишутся в журнал; пользователь включает их осознанно в редакторе сценариев.
 */
object ScenarioSafety {

    private const val PREFS = "evodeck_scenarios"
    private const val KEY_ALLOW_UNVERIFIED = "allow_unverified_features"

    fun allowUnverified(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_ALLOW_UNVERIFIED, false)

    fun setAllowUnverified(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ALLOW_UNVERIFIED, on).apply()
    }

    /**
     * Функции правила, которые при выключенном разрешении не выполнятся (только запись
     * в журнал). Чистая функция: редактор показывает предупреждение на карточке правила —
     * раньше пресеты «срабатывали», но внешне ничего не происходило.
     */
    fun blockedFeatures(rule: Rule, allowUnverified: Boolean): List<ScenarioFeature> {
        if (allowUnverified) return emptyList()
        return rule.actions.filterIsInstance<Action.Feature>()
            .mapNotNull { ScenarioFeatures.byId(it.feature) }
            .filter { it.availability != FeatureAvailability.VERIFIED }
            .distinctBy { it.id }
    }

    /**
     * Функции правила, которые не выполнятся без подтверждения владельца климата
     * (`ClimateRuntime.ownerPref`): все записи/нажатия через демон климата — климат,
     * сиденья, окна, запирание дверей. Адаптерные ключи (`PlatformAdapterClient`: люк, шторка, отпирание дверей)
     * это разрешение не требуют.
     * Раньше исполнитель писал «климат не разрешён владельцем» только в журнал, а карточка
     * правила молчала — внешне «сценарий не работает».
     */
    fun ownerBlocked(rule: Rule, ownerConfirmed: Boolean): List<ScenarioFeature> {
        if (ownerConfirmed) return emptyList()
        return rule.actions.filterIsInstance<Action.Feature>()
            .mapNotNull { ScenarioFeatures.byId(it.feature) }
            .filter { it.command !is FeatureCommand.Adapter }
            .distinctBy { it.id }
    }

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
