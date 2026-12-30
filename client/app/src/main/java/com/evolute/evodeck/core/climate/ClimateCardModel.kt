package com.evolute.evodeck.core.climate

/**
 * Модель кнопок карточки климата на главном экране (управление прямо на карточке).
 * Чистая логика без Android: какая кнопка какую команду шлёт, активна ли она,
 * можно ли её нажать и почему нельзя. Команды строятся только через
 * [ClimateCommands], доступность — только через [ClimatePolicy].
 */
enum class ClimateCardKey(
    val label: String,
    val control: ClimateControl,
    /**
     * Показывается прямо на карточке, если не все влезают крупно. Только живые
     * элементы с командой F515: подогрев (команды нет) — в «⋯».
     */
    val primary: Boolean,
    private val aboutText: String? = null
) {
    /** Питание климата: тот же тумблер, что клавиша в штатной панели. */
    POWER("Питание", ClimateControl.POWER, true),
    AUTO("Авто", ClimateControl.AUTO, true),
    AIRFLOW("Обдув", ClimateControl.AIRFLOW, true),
    FAN("Вентилятор", ClimateControl.FAN, true),
    DEFROST("Обдув стекла", ClimateControl.DEFROST, true),
    AC("Охлаждение (A/C)", ClimateControl.AC, false),
    /**
     * Обогрев заднего стекла и зеркал (0x214004a5): одна штатная кнопка включает оба,
     * поэтому подпись честная — «Стекло + зеркала».
     */
    REAR_DEFROST(
        "Стекло + зеркала", ClimateControl.REAR_DEFROST, false,
        "Обогрев заднего стекла и зеркал (включаются вместе)"
    ),
    RECIRC("Забор воздуха", ClimateControl.RECIRC, false),
    HEAT("Подогрев", ClimateControl.HEAT, false);

    /** Полное описание для подсказки/TalkBack; по умолчанию — [label]. */
    val about: String get() = aboutText ?: label
}

data class ClimateCardButton(
    val key: ClimateCardKey,
    /** Можно нажать: политика разрешает и команда построена. */
    val enabled: Boolean,
    /** Подсветка «включено». */
    val active: Boolean,
    /** Короткое значение под иконкой («лицо», «3», «вкл»), может быть пустым. */
    val value: String,
    /** Почему нельзя нажать; null — можно. */
    val reason: String?,
    /** Что уйдёт по нажатию; null — ничего. */
    val command: ClimateCommand?
) {
    /** Подсказка для долгого нажатия и TalkBack. */
    val hint: String
        get() = buildString {
            append(key.about)
            if (value.isNotBlank()) append(": ").append(value)
            if (reason != null) append(" — ").append(reason)
        }
}

data class ClimateTempControl(
    val target: Double?,
    val label: String,
    val down: ClimateCommand?,
    val up: ClimateCommand?,
    /** Причина, если шаг вниз/вверх недоступен (общая для пары). */
    val reason: String?
) {
    val canDown: Boolean get() = down != null
    val canUp: Boolean get() = up != null
}

/**
 * Размеры карточки климата (dp/sp). Экран ГУ 1920×1080 при 160 dpi, 1 dp ≈ 0,17 мм,
 * дистанция 60–80 см (ISO 15008, `docs/ARCHITECTURE.md`: цель ≥ 88 px, зазор ≥ 12 px).
 * Любая нажимаемая область на карточке — не меньше [MIN_TOUCH_DP]×[MIN_TOUCH_DP].
 */
object ClimateCardDims {
    const val MIN_TOUCH_DP = 88f
    /** Кнопки −/+ уставки и высота её строки. */
    const val TEMP_BUTTON_DP = 100f
    const val MAX_BUTTON_DP = 160f
    const val ICON_DP = 30f
    const val HEADER_ICON_DP = 28f
    const val LOCK_ICON_DP = 18f
    const val GAP_DP = 12f
    const val PADDING_DP = 16f
    /** Строка «Климат · в салоне 23° · Авто». */
    const val HEADER_DP = 30f
    const val FOOTER_DP = 26f
    /** Ниже — уставка [TEMP_COMPACT_SP], выше [TALL_HEIGHT_DP] — [TEMP_TALL_SP]. */
    const val ROOMY_HEIGHT_DP = 220f
    const val TALL_HEIGHT_DP = 320f

    const val TEMP_SP = 44f
    const val TEMP_COMPACT_SP = 40f
    const val TEMP_TALL_SP = 52f
    const val TEMP_UNIT_SP = 20f
    const val SIGN_SP = 40f
    const val TITLE_SP = 24f
    const val AUTO_SP = 26f
    /** Вторичный текст: состояние под иконкой, подпись внизу, статус в шапке. */
    const val VALUE_SP = 20f
    const val FOOTER_SP = 18f
    const val STATUS_SP = 20f
    /** Подписи кнопок в окне «⋯». */
    const val SHEET_LABEL_SP = 24f
}

data class ClimateCardLayout(
    val header: Boolean,
    val footer: Boolean,
    /** Кегль цифры уставки, sp. */
    val tempSp: Float,
    /** Кнопки режимов на карточке (кроме «⋯»). */
    val keys: List<ClimateCardKey>,
    /** Кнопка «⋯»: все элементы, пресеты, калибровка, разрешение, штатное меню. */
    val more: Boolean,
    val rows: Int,
    val perRow: Int,
    /** Ширина кнопки режима, не меньше [ClimateCardDims.MIN_TOUCH_DP]. */
    val buttonDp: Float
)

object ClimateCardModel {

    const val NO_STATE = "нет данных о состоянии"

    /** Поток свежий, управление разрешено, но уставки в нём нет: шагать не от чего. */
    const val NO_TARGET = ClimateSignals.NO_SETPOINT

    /** Короткие подписи направлений для 48-dp кнопки. */
    fun airflowShort(a: Airflow?): String = when (a) {
        Airflow.FACE -> "лицо"
        Airflow.FACE_FOOT -> "л+ноги"
        Airflow.FOOT -> "ноги"
        Airflow.FOOT_WINDOW -> "н+стекло"
        Airflow.WINDOW -> "стекло"
        null -> "—"
    }

    /** Элементы-тумблеры (эмуляция клавиши): повторное нажатие отменяет первое. */
    val TOGGLE_CONTROLS: Set<ClimateControl> = setOf(
        ClimateControl.POWER, ClimateControl.AUTO, ClimateControl.AC,
        ClimateControl.DEFROST, ClimateControl.REAR_DEFROST, ClimateControl.RECIRC
    )

    /** Сколько ждать readback тумблера после ответа демона, прежде чем снова пускать нажатие. */
    const val TOGGLE_SETTLE_MS = 2_000L

    /** Текущее состояние тумблера; null — элемент не тумблер или состояние неизвестно. */
    fun toggleState(state: ClimateState, control: ClimateControl): Boolean? = when (control) {
        ClimateControl.POWER -> state.power
        ClimateControl.AUTO -> state.auto
        ClimateControl.AC -> state.ac
        ClimateControl.DEFROST -> state.defrost
        ClimateControl.REAR_DEFROST -> state.rearDefrost
        ClimateControl.RECIRC -> state.recirc
        else -> null
    }

    private fun deg(v: Double?) = v?.let { String.format(java.util.Locale.ROOT, "%.1f", it) } ?: "—"
    private fun signed(v: Double) = String.format(java.util.Locale.ROOT, "%+.1f", v).replace('-', '−')

    /** «климат включён, вентилятор 4–5, A/C вкл, замеров 3». */
    fun conditionsLabel(points: List<CabinPoint>): String {
        if (points.isEmpty()) return "замеров нет"
        val on = points.first().condition.power == true
        val fans = points.mapNotNull { it.condition.fan }.sorted()
        val ac = points.map { ClimateCondition.acLabel(it.condition.ac) }.distinct().joinToString("/")
        return (if (on) "климат включён" else "климат выключен") +
            (if (on && fans.isNotEmpty()) ", вентилятор ${fans.first()}" + (if (fans.last() != fans.first()) "–${fans.last()}" else "") else "") +
            (if (on) ", A/C $ac" else "") + ", замеров ${points.size}"
    }

    private fun ago(ms: Long): String {
        val m = ms / 60_000
        return when {
            m < 0 -> "время неизвестно"
            m < 1 -> "только что"
            m < 60 -> "$m мин назад"
            m < 48 * 60 -> "${m / 60} ч назад"
            else -> "${m / 1440} дн. назад"
        }
    }

    /** Шапка карточки: «в салоне» — исправленная цифра, «датчик» — сырая, когда ошибка известна, но не применяется. */
    fun cabinBadge(shown: Double?, c: ClimateCalibration): String? {
        if (shown == null) return null
        val d = c.display()
        val t = String.format(java.util.Locale.ROOT, "%.0f°", shown)
        return when (d.source) {
            DisplayCorrection.Source.STALE, DisplayCorrection.Source.OTHER_MODE -> "датчик $t"
            else -> "в салоне ${if (d.approximate) "≈" else ""}$t"
        }
    }

    /** Слой показа: только цифра на экране. */
    fun displayLine(raw: Double?, c: ClimateCalibration): String {
        val d = c.display()
        val head = "Салон: датчик ${deg(raw)}"
        return when (d.source) {
            DisplayCorrection.Source.NONE -> "$head °C, поправки показа нет"
            DisplayCorrection.Source.MANUAL ->
                "$head → ${deg(c.apply(raw))} °C (поправка ${signed(-d.errorC)}, вручную; условия неизвестны)"
            DisplayCorrection.Source.MEASURED ->
                "$head → ${if (d.approximate) "≈" else ""}${deg(c.apply(raw))} °C (поправка ${signed(0.0 - d.errorC)}, " +
                    "замер ${ago(d.ageMs)}; ${conditionsLabel(d.points)})" +
                    (if (d.approximate) ". Приблизительно: ошибка плывёт или сменился режим обдува" else "")
            DisplayCorrection.Source.STALE ->
                "$head °C, без поправки: замер устарел (${ago(d.ageMs)}, ошибка была ${signed(d.errorC)}). Измерьте снова"
            DisplayCorrection.Source.OTHER_MODE ->
                "$head °C, без поправки: замер сделан в другом режиме (${conditionsLabel(d.points)}, ошибка была ${signed(d.errorC)})"
        }
    }

    /**
     * Слой уставки: что уйдёт в HVAC при выборе [target]. [machine] — что стоит в машине сейчас: после смены
     * режима там может оставаться прежняя уставка.
     */
    fun loopLine(target: Double?, machine: Double?, tuning: ClimateTuning, c: ClimateCalibration): String {
        val l = c.loop()
        val what = when (l.reason) {
            LoopCompensation.Reason.APPLIED -> "компенсация ${signed(l.compensationC)}, вкл; ${conditionsLabel(l.points)}"
            LoopCompensation.Reason.OFF -> "компенсация выкл"
            else -> "компенсация не применяется: ${l.reason.text}" +
                (if (l.points.isNotEmpty()) "; ${conditionsLabel(l.points)}" else "")
        }
        val wire = tuning.wire(target)
        val bias = if (tuning.biasC != 0.0) "смещение ${signed(tuning.biasC)}; " else ""
        val stays = if (wire != null && machine != null && kotlin.math.abs(machine - wire) >= tuning.reachedToleranceC) {
            " Сейчас в машине ${deg(machine)}."
        } else ""
        return "Уставка ${deg(target)} → в машину ${deg(wire)} ($bias$what).$stays"
    }

    /** Короткая пометка на карточку; null — компенсация выключена. */
    fun loopBadge(c: ClimateCalibration): String? = c.loop().let {
        when (it.reason) {
            LoopCompensation.Reason.OFF -> null
            LoopCompensation.Reason.APPLIED -> "уставка ${signed(it.compensationC)}"
            else -> "уставка без компенсации"
        }
    }

    /** «Авто EvoDeck» — коротко, под кнопкой. */
    fun evoAutoShort(v: EvoAutoView): String = when {
        !v.enabled -> "выкл"
        v.status == EvoClimateAuto.Status.PAUSED -> "пауза"
        v.status in EVO_ACTIVE -> v.phase?.let { airflowShort(it.airflow) } ?: "вкл"
        else -> "ждёт"
    }

    /** «Авто EvoDeck» — строка с причиной. */
    fun evoAutoLine(v: EvoAutoView): String {
        val head = "Авто EvoDeck"
        val phase = v.phase
        return when {
            !v.enabled -> "$head выключено: обдув меняете вы или штатный AUTO"
            v.status == EvoClimateAuto.Status.PAUSED -> "$head: пауза ${v.pauseMin} мин — ${v.reason}"
            v.status == EvoClimateAuto.Status.NATIVE_AUTO ->
                "$head ждёт: включён штатный AUTO, он сам ведёт обдув. Сменить — нажмите «Вентилятор»"
            v.status in EVO_ACTIVE && phase != null -> "$head: ${phase.label}, ${phase.airflow.label} — ${v.reason}"
            else -> "$head ждёт: ${v.reason}"
        }
    }

    private val EVO_ACTIVE = setOf(
        EvoClimateAuto.Status.KEEP, EvoClimateAuto.Status.HOLD, EvoClimateAuto.Status.LIMIT,
        EvoClimateAuto.Status.SWITCH, EvoClimateAuto.Status.SETTLING
    )

    /** Своя кнопка на карточке — только в свободной ячейке; прочие кнопки не вытесняет (тогда — «⋯»). */
    fun evoAutoOnCard(slots: Int, keys: Int): Boolean = slots - keys - 1 >= 1

    private fun whole(t: Double) = String.format(java.util.Locale.ROOT, "%.0f°", t).let { if (it == "-0°") "0°" else it }.replace('-', '−')

    /** Шапка карточки: «на улице −4°»; null — данных нет. */
    fun outsideBadge(state: ClimateState): String? = state.outsideTemp?.let { "на улице ${whole(it)}" }

    /** Окно «⋯»: всё, что машина сообщает о воздухе; null — ничего. */
    fun airLine(state: ClimateState): String? = listOfNotNull(
        outsideBadge(state),
        state.pm25In?.let { "PM2.5 в салоне $it" },
        state.pm25Out?.let { "PM2.5 снаружи $it" },
        state.airQuality?.let { "воздух снаружи: уровень $it (шкала не проверена)" },
        state.compressor?.let { if (it) "компрессор работает" else "компрессор стоит" }
    ).takeIf { it.isNotEmpty() }?.joinToString(" · ")?.replaceFirstChar { it.uppercase() }

    /** Штатный климат в этом режиме не управляется. Только подсказка: команды не блокируются. */
    fun powerHint(state: ClimateState): String? =
        if (state.ready == false) "машина не запущена — климат может не ответить" else null

    /** Клавиша AUTO только включает (машина, 2026-12-22): при включённом AUTO нажатие ничего не меняет. */
    fun autoHint(state: ClimateState): String? =
        if (state.auto == true) "AUTO уже включён — выключается вентилятором или обдувом" else null

    private fun onOff(v: Boolean?): String = when (v) {
        true -> "ВКЛ"
        false -> "ВЫКЛ"
        null -> "—"
    }

    /**
     * Шаг уставки. [target] — то, что показываем (ожидаемая уставка после нажатия
     * или readback машины). Шаг 0,5 °C, границы LO/HI.
     */
    fun temp(
        target: Double?,
        transportReady: Boolean,
        confirmed: Set<ClimateControl>,
        state: ClimateState,
        now: Long,
        gate: ClimateGate = ClimateGate.OPEN
    ): ClimateTempControl {
        val av = ClimatePolicy.availability(ClimateControl.TEMP, transportReady, confirmed, state, now, gate)
        val label = ClimateMath.label(target)
        if (!av.enabled) return ClimateTempControl(target, label, null, null, av.reason)
        if (target == null) return ClimateTempControl(null, label, null, null, NO_TARGET)
        val down = if (ClimateMath.canStep(target, -1)) ClimateMath.step(target, -1)?.let(ClimateCommands::temp) else null
        val up = if (ClimateMath.canStep(target, +1)) ClimateMath.step(target, +1)?.let(ClimateCommands::temp) else null
        val reason = when {
            down == null -> "минимум (LO)"
            up == null -> "максимум (HI)"
            else -> null
        }
        return ClimateTempControl(target, label, down, up, reason)
    }

    fun button(
        key: ClimateCardKey,
        transportReady: Boolean,
        confirmed: Set<ClimateControl>,
        state: ClimateState,
        now: Long,
        gate: ClimateGate = ClimateGate.OPEN
    ): ClimateCardButton {
        val av = ClimatePolicy.availability(key.control, transportReady, confirmed, state, now, gate)
        val (active, value, cmd, noCmdReason) = when (key) {
            // POWER — тумблер IVI_OFFKEY: команда всегда, значение = маркер нажатия.
            ClimateCardKey.POWER -> Quad(
                state.power == true, onOff(state.power), ClimateCommands.power(state), NO_STATE
            )
            ClimateCardKey.AUTO -> Quad(
                state.auto == true, onOff(state.auto), ClimateCommands.autoOn(state), NO_STATE
            )
            ClimateCardKey.AIRFLOW -> Quad(
                state.airflow != null && state.power == true, airflowShort(state.airflow),
                state.airflow?.let { ClimateCommands.airflow(it.next()) }, NO_STATE
            )
            ClimateCardKey.FAN -> Quad(
                (state.fan ?: 0) > 0 && state.power == true, state.fan?.toString() ?: "—",
                ClimateCommands.nextFan(state.fan)?.let(ClimateCommands::fan), NO_STATE
            )
            ClimateCardKey.AC -> Quad(
                state.ac == true, onOff(state.ac),
                state.ac?.let { ClimateCommands.ac(state, !it) }, NO_STATE
            )
            ClimateCardKey.DEFROST -> Quad(
                state.defrost == true, onOff(state.defrost),
                state.defrost?.let { ClimateCommands.defrost(state, !it) }, NO_STATE
            )
            ClimateCardKey.REAR_DEFROST -> Quad(
                state.rearDefrost == true, onOff(state.rearDefrost),
                // Осознанный компромисс: при неизвестном статусе (подпись «—») кнопка всё
                // равно доступна и шлёт нажатие «включить» вслепую — обогрев стекла и
                // зеркал нужен и без readback. Это единственный тумблер без сверки.
                ClimateCommands.rearDefrost(state, !(state.rearDefrost ?: false)), NO_STATE
            )
            ClimateCardKey.RECIRC -> Quad(
                state.recirc == true, onOff(state.recirc),
                state.recirc?.let { ClimateCommands.recirc(state, !it) }, NO_STATE
            )
            // Подогрев: у адаптера F515 нет ID_HVAC_HEAT_*: только показ «—» и причина.
            ClimateCardKey.HEAT -> Quad(false, "—", null, ClimateAvailability.NO_COMMAND)
        }
        val enabled = av.enabled && cmd != null
        val reason = when {
            !av.enabled -> av.reason ?: ClimateAvailability.NO_CONTROL
            cmd == null -> noCmdReason
            else -> null
        }
        return ClimateCardButton(key, enabled, active, value, reason, if (enabled) cmd else null)
    }

    fun buttons(
        transportReady: Boolean,
        confirmed: Set<ClimateControl>,
        state: ClimateState,
        now: Long,
        gate: ClimateGate = ClimateGate.OPEN
    ): List<ClimateCardButton> = ClimateCardKey.entries.map { button(it, transportReady, confirmed, state, now, gate) }

    /** В низкой карточке — только главное (AUTO, обдув, забор воздуха, подогрев). */
    fun visible(all: List<ClimateCardButton>, roomy: Boolean): List<ClimateCardButton> =
        if (roomy) all else all.filter { it.key.primary }

    /** Шапка: про данные и только про них. Поток встал — старые цифры за текущие не выдаём. */
    fun headerLine(feed: ClimateFeed, parts: List<String>): String =
        if (feed == ClimateFeed.NONE || feed == ClimateFeed.STALE) feed.label.orEmpty()
        else parts.joinToString(" · ").ifBlank { feed.label ?: "нет данных" }

    /**
     * Низ карточки: про управление и только про него; null — говорить нечего. Закрыто предохранителем — разрешение не просим: оно
     * ничего бы не изменило, и кнопку «Разрешить» нажимали бы снова и снова.
     */
    fun controlLine(gate: ClimateGate, owner: ClimateOwnerConfirm.UiState): String? = when {
        !gate.anyOpen -> gate.label
        owner == ClimateOwnerConfirm.UiState.UNREAD -> owner.label
        owner == ClimateOwnerConfirm.UiState.NOT_CONFIRMED || owner == ClimateOwnerConfirm.UiState.LOST ->
            "управление не разрешено · нажмите, чтобы разрешить"
        else -> null
    }

    /**
     * Подпись внизу карточки: общая причина, если ничего нельзя нажать, иначе
     * причина температуры; null — всё в порядке.
     */
    fun footer(temp: ClimateTempControl, shown: List<ClimateCardButton>): String? {
        val anyEnabled = temp.canDown || temp.canUp || shown.any { it.enabled }
        if (!anyEnabled) {
            return (listOfNotNull(temp.reason) + shown.mapNotNull { it.reason })
                .firstOrNull { it != ClimateAvailability.NO_COMMAND } ?: ClimateAvailability.NO_CONTROL
        }
        return if (!temp.canDown && !temp.canUp) temp.reason else null
    }

    /**
     * Раскладка карточки по её размеру (dp, без внутреннего padding).
     * Кнопки не мельчают ниже [ClimateCardDims.MIN_TOUCH_DP] и не сближаются ближе
     * [ClimateCardDims.GAP_DP]. Кнопка «⋯» есть всегда, когда есть хоть один слот:
     * через неё доступны все элементы, пресеты, калибровка и штатное меню.
     * Если все не влезают — на карточке только главные ([ClimateCardKey.primary]),
     * столько, сколько влезает (узкая 3×2: уставка + 2 кнопки + «⋯»).
     * Нет места даже на один ряд — только уставка; тап по цифре открывает «⋯».
     */
    fun layout(
        widthDp: Float,
        heightDp: Float,
        all: List<ClimateCardKey> = ClimateCardKey.entries
    ): ClimateCardLayout {
        val t = ClimateCardDims.MIN_TOUCH_DP
        val g = ClimateCardDims.GAP_DP
        val avail = heightDp - ClimateCardDims.TEMP_BUTTON_DP
        val rowsFit = when {
            avail >= t + g -> (avail / (t + g)).toInt()
            avail >= t -> 1 // ряд впритык: зазор с уставкой съедает Spacer
            else -> 0
        }
        val perRowFit = ((widthDp + g) / (t + g)).toInt().coerceAtLeast(1)
        val slots = rowsFit * perRowFit
        val keys = when {
            slots <= 1 -> emptyList()
            slots - 1 >= all.size -> all
            else -> all.filter { it.primary }.take(slots - 1)
        }
        val more = slots >= 1
        val count = keys.size + if (more) 1 else 0
        val rows = if (count == 0) 0 else (count + perRowFit - 1) / perRowFit
        val perRow = if (rows == 0) 0 else (count + rows - 1) / rows
        val buttonDp = if (perRow == 0) t else
            ((widthDp - g * (perRow - 1)) / perRow).coerceIn(t, ClimateCardDims.MAX_BUTTON_DP)
        var leftover = avail - rows * (t + g)
        val header = leftover >= ClimateCardDims.HEADER_DP + g
        if (header) leftover -= ClimateCardDims.HEADER_DP + g
        val footer = leftover >= ClimateCardDims.FOOTER_DP + g / 2
        val tempSp = when {
            heightDp >= ClimateCardDims.TALL_HEIGHT_DP -> ClimateCardDims.TEMP_TALL_SP
            heightDp >= ClimateCardDims.ROOMY_HEIGHT_DP -> ClimateCardDims.TEMP_SP
            else -> ClimateCardDims.TEMP_COMPACT_SP
        }
        return ClimateCardLayout(header, footer, tempSp, keys, more, rows, perRow, buttonDp)
    }

    private data class Quad(val active: Boolean, val value: String, val cmd: ClimateCommand?, val reason: String)
}
