package com.evolute.evodeck.core

/**
 * Буква передачи для карточки GEAR. Разбор логов — docs/GEAR-SPEED-SIGNALS.md.
 *
 * КАНДИДАТ, ПОДТВЕРДИТЬ P→R→N→D→P (и обратный порядок) НА МАШИНЕ, раздел 3 документа:
 * - [SELECTOR_ID] `0x21400149` — положение селектора: P=15, R=13, N=0, D=14 (по geartest,
 *   speedtest, vehall, vehall3; в SignalCatalog ошибочно назван `steering`);
 * - [REVERSE_ID] `0x21400448` — признак R: 1 только при `0x21400149` = 13. Имеет приоритет;
 * - `0x21400434` (поле `gear` в `State`; в `vehicle.json` не пишется, сценарии берут из `State`) — НЕ селектор,
 *   а состояние «стоянка / нейтраль / тяга»: R и D оба дают 3. Для буквы не используется.
 *
 * Незнакомый код селектора — сырое число с «?». Нет значения — «—». Буквы не придумываем;
 * таблицу менять только по записям с машины, тогда же поставить [VERIFIED] = true.
 * Чистый Kotlin — для unit-тестов.
 */
object GearMapper {

    const val SELECTOR_ID = "0x21400149"
    const val REVERSE_ID = "0x21400448"

    enum class Gear(val letter: String) { P("P"), R("R"), N("N"), D("D") }

    /** Код `0x21400149` → буква. Кандидат, требует проверки. */
    val SELECTOR: Map<Int, Gear> = mapOf(
        15 to Gear.P,
        13 to Gear.R,
        0 to Gear.N,
        14 to Gear.D
    )

    /** true — проверено 06.12.2026: P=15, D=14, R=13 и reverse=1 в R. */
    const val VERIFIED = true

    /**
     * Передача по сигналам; null — нет данных или незнакомый код.
     * @param selector значение `0x21400149` или null, если сигнал не пришёл
     * @param reverse значение `0x21400448` или null
     */
    fun map(selector: Int?, reverse: Int?): Gear? {
        if (reverse == 1) return Gear.R
        return selector?.let { SELECTOR[it] }
    }

    /** Текст карточки: «P/R/N/D», незнакомый код — «7?», нет данных — «—». */
    fun label(selector: Int?, reverse: Int?): String {
        map(selector, reverse)?.let { return it.letter }
        return if (selector == null) "—" else "$selector?"
    }

    /** Распознана ли передача (для цвета значения: распознана — основной, иначе приглушён). */
    fun known(selector: Int?, reverse: Int?): Boolean = map(selector, reverse) != null
}
