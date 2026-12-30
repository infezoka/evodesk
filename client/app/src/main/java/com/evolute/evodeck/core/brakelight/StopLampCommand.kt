package com.evolute.evodeck.core.brakelight

/**
 * Есть ли у машины команда «включить стоп-сигналы». Смотрим имена и доступ из её собственной таблицы свойств (`compat-names`,
 * `compat-props`), ничего не спрашивая и не записывая.
 *
 * На 251231 и 260717 такой команды нет: из 428 и 434 свойств с записью к стоп-сигналам не относится ни одно, а лампы запитаны прямо от
 * концевика педали (docs/BRAKE-HARDWARE.md). Дело не в правах, SELinux или `WriteGate`: открывать нечего. Имя, похожее на команду, на новой
 * прошивке — повод разбираться, а не отправлять.
 */
object StopLampCommand {
    const val BASE = "в машине нет команды «включить стоп-сигналы»: лампы питает концевик педали тормоза"

    private const val PEDAL = "(BRAKE|BRK|STOP)"
    private const val LAMP = "(LAMP|LIGHT|LMP)"
    private val NAME = Regex("$PEDAL.*$LAMP|$LAMP.*$PEDAL")

    private fun writable(access: Map<String, Int>): Set<String> = access.filterValues { it and 2 != 0 }.keys

    /** Имена свойств с записью, похожие на управление стоп-сигналами. */
    fun candidates(names: Map<String, String>, access: Map<String, Int>): List<String> =
        writable(access).mapNotNull { id -> names[id]?.takeIf { NAME.containsMatchIn(it) }?.let { "$it ($id)" } }.sorted()

    /** Почему лампами не управляем — для журнала и экрана. */
    fun why(names: Map<String, String>, access: Map<String, Int>): String {
        val commands = writable(access).count { it in names }
        val found = candidates(names, access)
        return when {
            commands == 0 -> "$BASE (таблица этой машины ещё не прочитана)"
            found.isEmpty() -> "$BASE (проверено по её таблице: команд $commands, для стоп-сигналов ни одной)"
            else -> "проверенной команды стоп-сигналов нет; похожая по имени — ${found.take(3).joinToString()} — не изучена, не отправляем"
        }
    }
}
