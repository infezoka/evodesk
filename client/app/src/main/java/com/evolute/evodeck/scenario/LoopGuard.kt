package com.evolute.evodeck.scenario

/**
 * Защита от зацикливания «правило → сигнал → то же правило».
 *
 * Движок помнит, какие сигналы правило записало последним выполнением, и в течение
 * `cooldownMs` не даёт триггеру на этот сигнал запустить правило снова.
 * Статические циклы между правилами ловит [CycleDetector]; здесь — только самозапуск,
 * который нельзя доказать статически (например, действие меняет сигнал дважды за шаг).
 */
internal object LoopGuard {

    /** Сигналы (ключ и propId), в которые правило пишет действиями. */
    fun writes(rule: Rule): Set<String> = rule.actions
        .flatMap { action ->
            when (action) {
                is Action.SetSignal -> SignalCatalog.tokens(action.signal)
                is Action.Feature -> featureTokens(action.feature)
                else -> emptyList()
            }
        }
        .toSet()

    /** Триггер сработал на сигнал, который это же правило только что записало. */
    fun suppress(writes: Set<String>, trigger: Trigger): Boolean {
        val signal = trigger.signalKey ?: return false
        return SignalCatalog.tokens(signal).any { it in writes }
    }

    /** PropId записываемой функции каталога; нажатия (Press) и адаптер сигналов не меняют. */
    private fun featureTokens(featureId: String): List<String> {
        val command = ScenarioFeatures.byId(featureId)?.command ?: return emptyList()
        val id = when (command) {
            is FeatureCommand.Write -> command.id
            is FeatureCommand.Press, is FeatureCommand.Adapter -> return emptyList()
        }
        return SignalCatalog.tokens(id)
    }
}
