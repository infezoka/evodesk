package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateSignals

/**
 * Та ли это раскладка ID, на которой проверяли команды (docs/FIRMWARE-COMPAT.md). Чистая логика.
 *
 * 23.12.2026 на машине тестера `0x21400466` оказался поворотником, а у нас это лючок бензобака; питание
 * климата меняло подсветку салона, обдув включал свет. Номера в прошивке сдвинуты, поэтому запись по ним
 * попадает в чужое устройство.
 */
object CarLayout {

    enum class Verdict { SAME, OTHER }

    /** Имена всех наших ID, взяты из самой прошивки: ошибка здесь закрыла бы запись на исправной машине. */
    val ANCHORS: Map<String, String> get() = ReferenceNames.ALL

    /** На проверенной машине эти ID есть всегда; у тестера 23.12.2026 не было ни одного. */
    val REFERENCE: List<String> = listOf(
        ClimateSignals.TARGET_FL, ClimateSignals.IN_CAR, VehicleGateway.ACCEL_POS_ID, "0x2140019c"
    )

    /** Одного-двух может не быть из-за комплектации; три — уже другая раскладка. */
    const val MISSING_LIMIT = 3

    /** Меньше совпавших имён — таблица не та или прочитана частично, по ней не судим. */
    const val MIN_ANCHORS = 50

    /** По таблице имён самой прошивки: самый надёжный признак. null — судить не по чему. */
    fun byNames(names: Map<String, String>): Verdict? {
        val ids = PropTables.ids(names)
        if (ANCHORS.any { (id, n) -> PropTables.movedTo(id, n, ids) != null || taken(id, n, names) }) return Verdict.OTHER
        val same = ANCHORS.count { (id, n) -> ids[n] == id }
        return if (same >= MIN_ANCHORS) Verdict.SAME else null
    }

    /** Под номером [id] в таблице машины другое имя: команда или чтение попали бы не туда. */
    fun taken(id: String, name: String, names: Map<String, String>): Boolean =
        names[id]?.let { now -> PropTables.aliases(name).none { it in PropTables.aliases(now) } } ?: false

    /** Меньше имён — обрывок: у прошивок их больше тысячи, а класс таблицы читается целиком. */
    const val MIN_TABLE = 100

    /** Начало и конец блоков, где 251231 и 260717 совпали полностью (LayoutTablesTest); остальное сдвинуто. */
    private val STABLE = listOf(0x21400000L..0x21400125L, 0x21402819L..0x2140ffffL, 0x21600000L..0x21600126L)

    /** Номер одинаков в обеих известных прошивках. На третьей это предположение, а не доказательство. */
    fun stable(id: String): Boolean = id.removePrefix("0x").toLongOrNull(16)?.let { v -> STABLE.any { v in it } } ?: false

    /**
     * Наши номера, которым нельзя верить: таблицы имён нет, а по списку свойств [access] раскладка чужая. Блоки, не менявшиеся
     * между известными прошивками, остаются. Таблица есть или раскладка похожа на нашу — пусто.
     */
    fun unsure(names: Map<String, String>, access: Set<String>): Set<String> =
        if (names.size >= MIN_TABLE || access.size < PropDump.MIN_PROPS || byPresence(access) != Verdict.OTHER) emptySet()
        else ReferenceNames.NAMES.filter { (id, n) -> !stable(id) && names[id]?.let { !taken(id, n, names) } != true }.keys

    /** По наличию [REFERENCE]: в списке свойств CarService или среди пришедших значений. */
    fun byPresence(present: Set<String>): Verdict? = when {
        present.isEmpty() -> null
        REFERENCE.count { it !in present } >= MISSING_LIMIT -> Verdict.OTHER
        else -> Verdict.SAME
    }
}

/**
 * Предохранитель записи в CarProperty: климат, сиденья, руль, сценарии, ПТФ. Пока раскладка не
 * подтверждена, по ID ничего не пишем: на чужой прошивке та же команда может включить фары или
 * отпереть двери. С 25.12.2026 закрывает и команды адаптеру по имени ключа (двери, люк, шторка, окна, режимы езды и
 * тяги — [adapterRefusal]): номер там верный, но прошивку мы не проверяли. Чтений и яркости экранов не
 * касается.
 */
object WriteGate {
    /** По убыванию доверия: таблица имён, список свойств, живой поток. */
    @Volatile private var names: CarLayout.Verdict? = null
    @Volatile private var props: CarLayout.Verdict? = null
    @Volatile private var live: CarLayout.Verdict? = null
    @Volatile private var propsFailed = false
    @Volatile private var logged: String? = null

    const val OTHER = "в этой прошивке другие номера сигналов, команды машине закрыты: они могли бы попасть в чужое устройство (свет, двери). Отправьте логи разработчику"
    const val UNKNOWN = "прошивка ещё не проверена, повторите через 15 секунд"

    fun onNames(table: Map<String, String>) { names = CarLayout.byNames(table); note() }

    /**
     * [ids] — наши сигналы, найденные в машине; [machine] — номера самой машины, без перевода по именам. Перевод делает чужую
     * раскладку похожей на нашу (260717 в журнале 26.12.2026: «имена=OTHER свойства=SAME поток=SAME»), поэтому
     * худший из двух ответов и есть ответ.
     */
    fun onProps(ids: Set<String>, machine: Set<String> = ids) { props = worst(ids, machine); propsFailed = false; note() }
    fun onLive(ids: Set<String>, machine: Set<String> = ids) { live = worst(ids, machine); note() }

    /** Чтение списка свойств не удалось: решение прежнее, но журнал не должен говорить «ещё не прочитан». */
    fun onPropsFailed() { propsFailed = true; note() }

    private fun worst(ids: Set<String>, machine: Set<String>): CarLayout.Verdict? {
        val v = CarLayout.byPresence(ids) ?: return null
        return if (CarLayout.byPresence(machine) == CarLayout.Verdict.OTHER) CarLayout.Verdict.OTHER else v
    }

    val verdict: CarLayout.Verdict? get() = names ?: props ?: live

    /** null — писать можно; иначе причина отказа для карточки и журнала. */
    fun refusal(): String? = when {
        // Чтение идёт по переведённым номерам: поток и список выглядят «как у нас», а команды — по старым ID.
        !CarIds.current.sameForWrite -> OTHER
        verdict == CarLayout.Verdict.SAME -> null
        verdict == CarLayout.Verdict.OTHER -> OTHER
        else -> UNKNOWN
    }

    /** Яркость экрана ГУ и приборки: это экраны, а не узлы машины. */
    private val DISPLAY_KEYS = setOf("ID_SETTING_LIGHT_IVI", "ID_IC_BRIGHTNESS")

    /** То же для команды вендорскому адаптеру по имени ключа [key]. */
    fun adapterRefusal(key: String): String? = if (key in DISPLAY_KEYS) null else refusal()

    private fun note() {
        val text = describe()
        if (text == logged) return
        logged = text
        Journal.line("compat: $text")
    }

    /** Строка журнала: решение и на чём оно основано. */
    internal fun describe(): String = "запись в машину по ID: ${if (refusal() == null) "разрешена" else "закрыта"} " +
            "(имена=${names ?: "-"} свойства=${props ?: "-"} поток=${live ?: "-"}): " +
            listOf(
                "по таблице имён " + word(names, "судить нельзя"),
                "по списку свойств " + word(props, if (propsFailed) "неизвестно, прочитать не удалось" else "неизвестно, ещё не прочитан"),
                "по потоку " + word(live, "неизвестно, данных от машины ещё нет")
            ).joinToString("; ")

    /** SAME и OTHER — о номерах сигналов. Сама прошивка при OTHER опознана: её сборка — в строке «профиль прошивки». */
    private fun word(v: CarLayout.Verdict?, none: String) = when (v) {
        CarLayout.Verdict.SAME -> "номера как на проверенной 251231"
        CarLayout.Verdict.OTHER -> "номера другие"
        null -> none
    }

    internal fun resetForTest() {
        names = null
        props = null
        live = null
        propsFailed = false
        logged = null
    }
}
