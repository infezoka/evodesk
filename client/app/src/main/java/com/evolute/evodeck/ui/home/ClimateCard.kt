package com.evolute.evodeck.ui.home

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.climate.ClimateAvailability
import com.evolute.evodeck.core.climate.Airflow
import com.evolute.evodeck.core.climate.ClimateCalibration
import com.evolute.evodeck.core.climate.ClimateCalibrationRuntime
import com.evolute.evodeck.core.climate.ClimateCardButton
import com.evolute.evodeck.core.climate.ClimateCardDims
import com.evolute.evodeck.core.climate.ClimateCardKey
import com.evolute.evodeck.core.climate.ClimateCardModel
import com.evolute.evodeck.core.climate.ClimateCommand
import com.evolute.evodeck.core.climate.ClimateCommands
import com.evolute.evodeck.core.climate.ClimateControl
import com.evolute.evodeck.core.climate.ClimateLimits
import com.evolute.evodeck.core.climate.ClimateMath
import com.evolute.evodeck.core.climate.ClimateMode
import com.evolute.evodeck.core.climate.ClimateOwnerConfirm
import com.evolute.evodeck.core.climate.ClimatePolicy
import com.evolute.evodeck.core.climate.ClimatePreset
import com.evolute.evodeck.core.climate.ClimateResult
import com.evolute.evodeck.core.climate.ClimateRuntime
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.climate.ClimateTargetSync
import com.evolute.evodeck.core.climate.ClimateSetpoint
import com.evolute.evodeck.core.climate.ClimateTuning
import com.evolute.evodeck.core.climate.ClimateTuningRuntime
import com.evolute.evodeck.core.climate.EvoAutoView
import com.evolute.evodeck.core.climate.EvoClimateAutoRuntime
import com.evolute.evodeck.core.climate.TempHysteresis
import com.evolute.evodeck.core.climate.UserClimatePreset
import com.evolute.evodeck.core.climate.UserClimatePresets
import com.evolute.evodeck.profile.ProfileStore
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoBg
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoMotion
import com.evolute.evodeck.ui.theme.EvoWarn
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val TOUCH = ClimateCardDims.MIN_TOUCH_DP.dp
private val GAP = ClimateCardDims.GAP_DP.dp

/** Ячейка сетки кнопок. */
private sealed interface GridItem {
    class Mode(val button: ClimateCardButton) : GridItem
    object EvoAuto : GridItem
    object More : GridItem
}

/**
 * Размеры карточки климата, посчитанные от её фактической площади.
 * Нижние границы — эргономика [ClimateCardDims] (цель 88 dp, зазор 12 dp),
 * верхние растут вместе с карточкой: кнопки, иконки и цифра не «застревают»
 * в мелких размерах, а большая карточка не остаётся с пустыми зонами.
 */
private data class ClimateScale(
    val pad: Float,
    val gap: Float,
    val tempH: Float,
    val tempSp: Float,
    val tempUnitSp: Float,
    val signSp: Float,
    val buttonW: Float,
    val buttonH: Float,
    val header: Boolean,
    val footer: Boolean,
    val rows: Int,
    val perRow: Int,
    val more: Boolean,
    val keys: List<ClimateCardKey>,
    val titleSp: Float,
    val statusSp: Float,
    val footerSp: Float,
    val headerH: Float,
    val headerIcon: Float,
    /** Широкая карточка (w/h ≥ 3): уставка слева, кнопки справа. */
    val horizontal: Boolean = false,
    /** Ширина блока уставки в широкой раскладке. */
    val tempBlockW: Float = 0f,
    /** Сторона кнопок −/+ (широкая раскладка). */
    val signSize: Float = 0f,
    /** Есть место под полосу пресетов (встроенные + ) прямо на карточке. */
    val presetRow: Boolean = false,
    /** Высота полосы пресетов, dp. */
    val chipH: Float = 0f,
    /** Есть свободная ячейка под кнопку «Авто EvoDeck». */
    val evoAuto: Boolean = false
)

/**
 * Раскладка климата от размера карточки (dp). Кнопки не мельчают ниже 88 dp, зазор —
 * 12…16 dp. На широкой карточке (6×2, 8×2) уставка уходит влево (~40 % ширины),
 * а кнопки занимают всю правую часть по weight — без пустых полос.
 */
private fun climateScale(widthDp: Float, heightDp: Float, presets: Boolean = false): ClimateScale {
    val minSide = minOf(widthDp, heightDp).coerceAtLeast(1f)
    val pad = (minSide * 0.05f).coerceIn(12f, 24f)
    val w = (widthDp - pad * 2f).coerceAtLeast(1f)
    val h = (heightDp - pad * 2f).coerceAtLeast(1f)
    val gap = (minSide * 0.03f).coerceIn(ClimateCardDims.GAP_DP, 16f)
    val unit = (minOf(w, h) * 0.32f).coerceIn(ClimateCardDims.MIN_TOUCH_DP, 150f)

    val all = ClimateCardKey.entries

    // Широкая карточка: слева блок уставки, справа сетка кнопок на всю ширину.
    // На реальной панели 6×2 — это ≈2,7 (а не ровно 3), поэтому порог 2,5.
    if (widthDp >= heightDp * 2.5f) {
        // Полоса пресетов — под уставкой; уставке остаётся не меньше 88 dp.
        val chipH = presetStripHeight(h)
        val presetRow = presets && h - chipH - gap >= ClimateCardDims.MIN_TOUCH_DP
        val tempBlockH = if (presetRow) h - chipH - gap else h
        val sign = (tempBlockH * 0.35f).coerceIn(ClimateCardDims.MIN_TOUCH_DP, 96f)
        val leftW = (w * 0.42f)
            .coerceAtLeast(sign * 2f + gap * 2f + 60f)
            .coerceAtMost(w - ClimateCardDims.MIN_TOUCH_DP - gap)
        val rightW = (w - leftW - gap).coerceAtLeast(ClimateCardDims.MIN_TOUCH_DP)
        val textW = (leftW - sign * 2f - gap * 2f).coerceAtLeast(40f)
        val tempSp = minOf(tempBlockH * 0.72f * 0.72f, textW / 2.5f).coerceIn(28f, 72f)
        val perRowFit = ((rightW + gap) / (ClimateCardDims.MIN_TOUCH_DP + gap)).toInt().coerceIn(1, 6)
        val rowsFit = ((h + gap) / (ClimateCardDims.MIN_TOUCH_DP + gap)).toInt().coerceIn(1, 3)
        val slots = rowsFit * perRowFit
        val keys = if (slots - 1 >= all.size) all else all.filter { it.primary }.take((slots - 1).coerceAtLeast(0))
        val evoAuto = ClimateCardModel.evoAutoOnCard(slots, keys.size)
        val count = keys.size + 1 + (if (evoAuto) 1 else 0)
        val rows = ((count + perRowFit - 1) / perRowFit).coerceAtLeast(1)
        val perRow = (count + rows - 1) / rows
        return ClimateScale(
            pad = pad, gap = gap, tempH = tempBlockH, tempSp = tempSp,
            tempUnitSp = (tempSp * 0.42f).coerceIn(12f, 30f),
            signSp = (sign * 0.40f).coerceIn(24f, 64f),
            buttonW = (rightW - gap * (perRow - 1)) / perRow,
            buttonH = (h - gap * (rows - 1)) / rows,
            header = false, footer = false, rows = rows, perRow = perRow,
            more = true, keys = keys,
            titleSp = (minSide * 0.09f).coerceIn(14f, 40f),
            statusSp = (minSide * 0.08f).coerceIn(13f, 34f),
            footerSp = (minSide * 0.07f).coerceIn(13f, 28f),
            headerH = 0f,
            headerIcon = (minSide * 0.10f).coerceIn(20f, 44f),
            horizontal = true,
            tempBlockW = leftW,
            signSize = sign,
            presetRow = presetRow,
            chipH = chipH,
            evoAuto = evoAuto
        )
    }

    val perRowFit = ((w + gap) / (unit + gap)).toInt().coerceIn(1, 4)
    // Сколько рядов кнопок влезает, оставив уставке не меньше 88 dp.
    val needRows = ((all.size + 1 + perRowFit - 1) / perRowFit).coerceIn(1, 3)
    var rows = 0
    for (r in 1..needRows) {
        val buttonsH = r * unit + (r - 1) * gap
        if (h - buttonsH - gap >= ClimateCardDims.MIN_TOUCH_DP) rows = r else break
    }
    if (rows == 0) rows = 1
    val buttonsH = rows * unit + (rows - 1) * gap
    val tempAvail = (h - buttonsH - gap).coerceAtLeast(44f)
    val tempH0 = tempAvail.coerceAtMost(h * 0.72f).coerceAtLeast(minOf(ClimateCardDims.MIN_TOUCH_DP, h * 0.5f))
    val headerH = (unit * 0.34f).coerceAtLeast(24f)
    val footerH = (unit * 0.24f).coerceAtLeast(16f)
    val leftover0 = tempAvail - tempH0
    val header0 = leftover0 >= headerH + gap
    val footer0 = leftover0 - (if (header0) headerH + gap else 0f) >= footerH + gap * 0.5f
    // Полоса пресетов занимает место уставки, только если там не нужны шапка/подпись
    // и уставка остаётся крупной (≥ 88 dp).
    val chipH = presetStripHeight(h)
    val presetRow = presets && !header0 && !footer0 &&
        tempAvail - chipH - gap >= ClimateCardDims.MIN_TOUCH_DP
    val tempH = if (presetRow) tempAvail - chipH - gap else tempH0
    val leftover = tempAvail - tempH - (if (presetRow) chipH + gap else 0f)
    val header = !presetRow && leftover >= headerH + gap
    val footer = !presetRow && leftover - (if (header) headerH + gap else 0f) >= footerH + gap * 0.5f
    val slots = rows * perRowFit
    val keys = when {
        slots - 1 >= all.size -> all
        else -> all.filter { it.primary }.take((slots - 1).coerceAtLeast(0))
    }
    val evoAuto = ClimateCardModel.evoAutoOnCard(slots, keys.size)
    val count = keys.size + 1 + (if (evoAuto) 1 else 0)
    val perRow = (count + rows - 1) / rows
    val tempSp = minOf(tempH * 0.72f, (w - 2 * unit - 2 * gap).coerceAtLeast(110f) / 2.6f)
        .coerceIn(28f, 96f)
    return ClimateScale(
        pad = pad, gap = gap, tempH = tempH, tempSp = tempSp,
        tempUnitSp = (tempSp * 0.42f).coerceIn(12f, 30f),
        signSp = (tempH * 0.40f).coerceIn(24f, 64f),
        buttonW = (w - gap * (perRow - 1)) / perRow,
        buttonH = (buttonsH - gap * (rows - 1)) / rows,
        header = header, footer = footer, rows = rows, perRow = perRow,
        more = true, keys = keys,
        titleSp = (minSide * 0.09f).coerceIn(14f, 40f),
        statusSp = (minSide * 0.08f).coerceIn(13f, 34f),
        footerSp = (minSide * 0.07f).coerceIn(13f, 28f),
        headerH = headerH,
        headerIcon = (minSide * 0.10f).coerceIn(20f, 44f),
        signSize = tempH.coerceIn(ClimateCardDims.MIN_TOUCH_DP, 104f),
        presetRow = presetRow,
        chipH = chipH,
        evoAuto = evoAuto
    )
}

/**
 * Карточка климата на главном экране (вне режима правки).
 *
 * Крупно (≥ 88 dp, зазор ≥ 12 dp): уставка −/+ и столько главных кнопок
 * (AUTO, обдув, вентилятор, обдув стекла), сколько влезает, плюс «⋯» — окно со
 * всеми элементами, пресетами, калибровкой, разрешением и штатным меню HVAC.
 * Раскладка — [ClimateCardModel.layout]. У фона нет действий: промах мимо
 * кнопки ничего не открывает.
 *
 * Уставка: шаги −/+ показываются сразу и копятся; команда уходит одна, с
 * последним значением, через [ClimateTargetSync.DEBOUNCE_MS]. Readback машины —
 * через гистерезис. Сброс при смене карточки/профиля.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ClimateWidget(
    w: HomeWidget,
    vehicle: VehicleGateway.State,
    onOpenHvac: () -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember { ClimateRuntime.controller(ctx) }
    val confirmed by ClimateRuntime.confirmed.collectAsState()
    val evoAuto by EvoClimateAutoRuntime.view.collectAsState()
    // Настройка уставки: смещение отправки и мёртвая зона подтверждения (SharedPreferences).
    val baseTuning by ClimateTuningRuntime.tuning.collectAsState()
    // Калибровка датчика: поправка показа и (если включена) компенсация уставки.
    val calibration by ClimateCalibrationRuntime.calibration.collectAsState()
    val tuning = remember(baseTuning, calibration) { ClimateSetpoint.tuning(baseTuning, calibration) }
    LaunchedEffect(Unit) {
        ClimateTuningRuntime.configure(ctx)
        // ADB при холодном старте может быть ещё не готов: читаем файл подтверждений
        // с повторами, иначе карточка показывает «замки» до перезапуска приложения.
        // Первый запуск после апдейта: stage ассетов/DoIP занимают ADB дольше — 10 частых
        // попыток, затем несколько редких (ограниченно, корутина гаснет вместе с карточкой).
        repeat(10) {
            ClimateRuntime.refresh(ctx)
            if (ClimateRuntime.confirmed.value.isNotEmpty()) return@LaunchedEffect
            kotlinx.coroutines.delay(1500)
        }
        repeat(6) {
            kotlinx.coroutines.delay(10_000)
            ClimateRuntime.refresh(ctx)
            if (ClimateRuntime.confirmed.value.isNotEmpty()) return@LaunchedEffect
        }
    }

    // Смена профиля без пересоздания карточки — сбросить гистерезис и ожидания.
    var profileId by remember { mutableStateOf(ProfileStore.peekActiveId(ctx)) }
    val resetKey = w.id to profileId

    // Время получения снимка на стороне EvoDeck: ts EvoCar может быть не в эпохе.
    val receivedAt = remember(vehicle) { if (vehicle.raw.isEmpty()) 0L else System.currentTimeMillis() }
    val rawState = remember(vehicle, receivedAt) { ClimateSignals.fromRaw(vehicle.raw, receivedAt) }
    LaunchedEffect(vehicle.raw.isEmpty(), ClimateSignals.reportKey(vehicle.raw)) { ClimateRuntime.noteSignals(vehicle.raw) }

    // Показ салона: сдвиг калибровки + гистерезис, чтобы цифра не дёргалась.
    val hysteresis = remember(resetKey) { TempHysteresis() }
    var shownTemp by remember(resetKey) { mutableStateOf<Double?>(null) }
    LaunchedEffect(hysteresis, rawState.currentTemp, calibration.displayOffsetC) {
        shownTemp = hysteresis.update(calibration.apply(rawState.currentTemp))
    }
    val state = remember(rawState, shownTemp) { rawState.copy(currentTemp = shownTemp) }
    val currentState by rememberUpdatedState(state)

    var showCal by remember { mutableStateOf(false) }
    var showPresets by remember { mutableStateOf(false) }
    var showOwner by remember { mutableStateOf(false) }
    var showTuning by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    // Долгое нажатие на обдув/вентилятор — выбор уровня/направления списком.
    var picker by remember { mutableStateOf<ClimateCardKey?>(null) }
    // Оптимистичные значения: серия быстрых нажатий идёт вперёд, не дожидаясь readback.
    var fanOverride by remember(resetKey) { mutableStateOf<Int?>(null) }
    var airflowOverride by remember(resetKey) { mutableStateOf<Airflow?>(null) }
    // Вместо тостов: причина последней неудачи строкой внизу карточки (гаснет сама).
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeSeq by remember { mutableStateOf(0) }
    var ownerBusy by remember { mutableStateOf(false) }
    var ownerError by remember { mutableStateOf<String?>(null) }
    // Пользовательские пресеты ([UserClimatePresets]); перечитываются после сохранения/удаления.
    var userPresets by remember { mutableStateOf(runCatching { UserClimatePresets.list(ctx) }.getOrDefault(emptyList())) }
    var presetEditor by remember { mutableStateOf<ClimatePresetEditor?>(null) }
    // Полоса пресетов на карточке — только по запросу (тумблер в «Настройках пресетов»).
    var presetsOnCard by remember { mutableStateOf(UserClimatePresets.showOnCard(ctx)) }
    var cardPresets by remember { mutableStateOf(UserClimatePresets.cardVisible(ctx)) }
    // Нет ни одного подтверждённого элемента — тап по серой кнопке ведёт к разрешению.
    val needsOwner = confirmed.isEmpty()

    /** Результат/причина — строкой внизу карточки, без всплывающих уведомлений. */
    fun say(text: String) {
        notice = text
        noticeSeq++
    }

    /** «Авто EvoDeck»: включить можно только при разрешённом управлении, выключить — всегда. */
    fun toggleEvoAuto() {
        if (!evoAuto.enabled && ClimateControl.AIRFLOW !in confirmed) {
            showOwner = true
            return
        }
        val on = !evoAuto.enabled
        EvoClimateAutoRuntime.setEnabled(ctx, on)
        say(if (on) "Авто EvoDeck включено" else "Авто EvoDeck выключено, обдув остался как был")
    }

    // Уставка: optimistic + debounce + гистерезис readback ([ClimateTargetSync]).
    // Гистерезис — из настройки: при её смене ожидание пересоздаётся (без «залипания»).
    val sync = remember(resetKey, tuning.deadbandC) {
        ClimateTargetSync(deadbandC = tuning.deadbandC)
    }
    val tuningNow by rememberUpdatedState(tuning)
    var syncVersion by remember { mutableStateOf(0) }
    val sendSignal = remember(sync) { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(sync, rawState.targetTemp, tuning.shiftC, tuning.deadbandC) {
        // Readback машины смещён на shiftC: в ожидание/гистерезис идёт значение в
        // «человеческом» виде, иначе подтверждение никогда не совпадёт.
        sync.onReadback(rawState.targetTemp?.let { tuning.display(it, sync.shown) }, System.currentTimeMillis())
        syncVersion++
    }

    // Часы: свежесть данных, снятие неподтверждённого ожидания, смена профиля.
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(sync) {
        while (true) {
            delay(1_000)
            now = System.currentTimeMillis()
            if (sync.expire(now)) {
                // Ожидание не подтвердилось: показ вернулся к машине — причина в журнал.
                sync.expiredReason?.let { Journal.line("Климат: $it") }
                syncVersion++
            }
            val p = ProfileStore.peekActiveId(ctx)
            if (p != profileId) profileId = p
        }
    }

    // Воркер отправки уставки: одна команда в пути, последнее значение после паузы.
    LaunchedEffect(sync) {
        while (true) {
            val wait = sync.waitMs(System.currentTimeMillis())
            if (wait == null) { sendSignal.receive(); continue }
            if (wait > 0L) { delay(wait); continue }
            val v = sync.takeDue(System.currentTimeMillis()) ?: continue
            syncVersion++
            var ok = false
            val bias = tuningNow
            // Показ — выбранная уставка v; в HVAC уходит v + смещение.
            val wire = bias.wire(v)
            if (wire == null) {
                // Значение вне сетки/диапазона — ничего не шлём, ожидание снимаем.
                sync.onSendResult(false, System.currentTimeMillis())
                syncVersion++
                continue
            }
            val limit = ClimateSetpoint.limitWarning(v, bias)
            Journal.line("Климат: " + ClimateSetpoint.describe(v, bias) + (limit?.let { "; $it" } ?: ""))
            try {
                when (val r = controller.execute(ClimateCommands.temp(wire), currentState)) {
                    is ClimateResult.Sent -> ok = true
                    is ClimateResult.Unknown -> ok = true
                    is ClimateResult.Rejected -> say(r.reason)
                    is ClimateResult.Failed -> say(r.reason)
                }
            } finally {
                if (sync.onSendResult(ok, System.currentTimeMillis())) sendSignal.trySend(Unit)
                syncVersion++
            }
            if (ok && limit != null) say(limit)
        }
    }

    /** Команды пресета: уставка уже со смещением, отфильтровано по каналу и свежести. */
    fun presetCommands(preset: ClimatePreset): List<ClimateCommand> =
        ClimatePreset.commands(preset, state, tuning).filter { cmd ->
            ClimatePolicy.availability(cmd.control, controller.transportReady, confirmed, state, now).enabled
        }

    /**
     * Защита тумблеров (POWER/AUTO/A-C/обдув стекла/заднее стекло/забор воздуха) от
     * двойного тапа: пока команда элемента в пути и машина ещё не отдала новое
     * состояние, повторное нажатие не уходит — иначе вторая команда, построенная от
     * старого состояния, вернула бы всё назад. Снимается в `finally`, не позже
     * [ClimateCardModel.TOGGLE_SETTLE_MS] после ответа демона.
     */
    var busy by remember { mutableStateOf(emptySet<ClimateControl>()) }

    fun send(cmd: ClimateCommand?, onResult: ((Boolean) -> Unit)? = null) {
        if (cmd == null) return
        val control = cmd.control
        val guarded = control in ClimateCardModel.TOGGLE_CONTROLS
        if (guarded) {
            if (control in busy) return
            busy = busy + control
        }
        scope.launch {
            try {
                val before = ClimateCardModel.toggleState(currentState, control)
                val r = controller.execute(cmd, currentState)
                when (r) {
                    is ClimateResult.Sent -> Unit
                    is ClimateResult.Unknown -> Unit
                    is ClimateResult.Rejected -> say(r.reason)
                    is ClimateResult.Failed -> say(r.reason)
                }
                onResult?.invoke(r is ClimateResult.Sent || r is ClimateResult.Unknown)
                if (guarded && (r is ClimateResult.Sent || r is ClimateResult.Unknown)) {
                    // Ждём, пока поток EvoCar отдаст новое состояние (или истечёт срок).
                    val until = System.currentTimeMillis() + ClimateCardModel.TOGGLE_SETTLE_MS
                    while (System.currentTimeMillis() < until &&
                        ClimateCardModel.toggleState(currentState, control) == before
                    ) delay(100)
                }
            } finally {
                if (guarded) busy = busy - control
            }
        }
    }

    /** Вентилятор: короткое нажатие — следующая ступень, без ожидания readback. */
    fun pressFan() {
        val next = ClimateCommands.nextFan(fanOverride ?: state.fan) ?: return
        fanOverride = next
        send(ClimateCommands.fan(next))
    }

    /**
     * Обдув: абсолютная цель (код режима в `0x21400362`), показываем сразу. Команда не
     * ушла — оптимистичное значение снимаем сразу, а не через 6 с: на карточке остаётся
     * фактический режим машины, а не «прыжок» назад без причины.
     */
    fun setAirflow(target: Airflow) {
        val cmd = ClimateCommands.airflow(target) ?: return
        airflowOverride = target
        send(cmd) { ok -> if (!ok && airflowOverride == target) airflowOverride = null }
    }

    /** Обдув: короткое нажатие — следующее направление. */
    fun pressAirflow() {
        setAirflow((airflowOverride ?: state.airflow ?: Airflow.FACE).next())
    }

    // Машина подтвердила — оптимистичное значение больше не нужно.
    LaunchedEffect(rawState.fan) {
        if (fanOverride != null && rawState.fan == fanOverride) fanOverride = null
    }
    LaunchedEffect(rawState.airflow) {
        if (airflowOverride != null && rawState.airflow == airflowOverride) airflowOverride = null
    }
    // Не подтвердилось (машина на пределе/не приняла) — через 6 с показываем фактическое.
    LaunchedEffect(fanOverride) {
        val v = fanOverride ?: return@LaunchedEffect
        delay(6_000)
        if (fanOverride == v) fanOverride = null
    }
    LaunchedEffect(airflowOverride) {
        val v = airflowOverride ?: return@LaunchedEffect
        delay(6_000)
        if (airflowOverride == v) airflowOverride = null
    }

    val shownTarget = syncVersion.let { sync.shown }
    val pending = syncVersion.let { sync.pending }
    val temp = ClimateCardModel.temp(shownTarget, controller.transportReady, confirmed, state, now)
    val shownState = remember(state, fanOverride, airflowOverride) {
        state.copy(fan = fanOverride ?: state.fan, airflow = airflowOverride ?: state.airflow)
    }
    val buttons = ClimateCardModel.buttons(controller.transportReady, confirmed, shownState, now)

    /** Шаг уставки ±0,5 °C: показать сразу, отправить последним значением после паузы. */
    fun stepTemp(dir: Int) {
        val base = shownTarget ?: return
        if (!ClimateMath.canStep(base, dir)) return
        val next = ClimateMath.step(base, dir) ?: return
        sync.step(next, System.currentTimeMillis())
        syncVersion++
        sendSignal.trySend(Unit)
    }

    /**
     * Калибровка из диалога. Сменилась компенсация — выбранная уставка остаётся прежней, а в машину уходит
     * новое значение (E=0 возвращает исходное). Серия нажатий уходит одной командой ([ClimateTargetSync]).
     */
    fun setCalibration(next: ClimateCalibration) {
        val keep = shownTarget
        val before = calibration.loopCompensationC
        ClimateCalibrationRuntime.set(next)
        if (ClimateCalibrationRuntime.calibration.value.loopCompensationC == before) return
        if (keep != null && state.power == true) {
            sync.step(keep, System.currentTimeMillis())
            syncVersion++
            sendSignal.trySend(Unit)
        } else {
            say("Климат выключен: после включения проверьте уставку")
        }
    }

    LaunchedEffect(noticeSeq) {
        if (notice != null) {
            delay(4_000)
            notice = null
        }
    }

    /**
     * Очередь команд пресета: строго по одной, с паузой не меньше
     * [ClimateLimits.MIN_INTERVAL_MS]. Уставку показываем сразу, пока машина
     * не подтвердит readback. Ошибки — строкой на карточке, не тостом.
     */
    fun applyCommands(title: String, cmds: List<ClimateCommand>, limit: String? = null) {
        if (cmds.isEmpty()) {
            say("$title: нет доступных команд")
            return
        }
        scope.launch {
            val rejected = ArrayList<String>(cmds.size)
            cmds.forEachIndexed { index, cmd ->
                if (index > 0) delay(ClimateLimits.MIN_INTERVAL_MS + 100L)
                val isTemp = cmd.control == ClimateControl.TEMP
                // В команде уже смещённое значение; на карточке показываем выбранное пресетом.
                val target = if (isTemp) cmd.value.toDoubleOrNull()?.let { tuning.display(it) } else null
                if (target != null) { sync.markSending(target); syncVersion++ }
                val r = controller.execute(cmd, currentState)
                if (target != null) {
                    val appeared = sync.onSendResult(
                        r is ClimateResult.Sent || r is ClimateResult.Unknown,
                        System.currentTimeMillis()
                    )
                    if (appeared) sendSignal.trySend(Unit)
                    syncVersion++
                }
                when (r) {
                    is ClimateResult.Sent, is ClimateResult.Unknown -> Unit
                    is ClimateResult.Rejected -> rejected += r.reason
                    is ClimateResult.Failed -> {
                        say("$title не выполнен: ${r.reason}")
                        return@launch
                    }
                }
            }
            if (rejected.isNotEmpty()) {
                say("$title выполнен частично: ${rejected.joinToString("; ")}")
            } else if (limit != null) {
                say(limit)
            }
        }
    }

    fun applyPreset(preset: ClimatePreset) =
        applyCommands(
            "Пресет «${preset.label}»", presetCommands(preset), ClimateSetpoint.limitWarning(preset.targetC, tuning)
        )

    /** Команды пресета: уставка идёт со смещением настройки, недоступное отбрасывается. */
    fun userPresetCommands(p: UserClimatePreset): List<ClimateCommand> =
        ClimateSetpoint.shifted(UserClimatePresets.commands(p, state), state, tuning).filter { cmd ->
            ClimatePolicy.availability(cmd.control, controller.transportReady, confirmed, state, now).enabled
        }

    fun applyUserPreset(p: UserClimatePreset) =
        applyCommands("Пресет «${p.name}»", userPresetCommands(p), ClimateSetpoint.limitWarning(p.temp, tuning))

    /** Сохранение редактора: возвращает текст ошибки для окна, null — успех. */
    fun savePresetEditor(id: String?, d: ClimatePresetDraft): String? {
        if (id == null && userPresets.size >= UserClimatePresets.MAX) {
            return "Лимит ${UserClimatePresets.MAX} пресетов — удалите лишний"
        }
        return runCatching {
            UserClimatePresets.save(ctx, userPresetOf(id, d))
            userPresets = UserClimatePresets.list(ctx)
            say("Пресет «${d.name}» сохранён")
            null
        }.getOrElse { "Не сохранилось: ${it.message ?: it.javaClass.simpleName}" }
    }

    fun deleteUserPreset(id: String, name: String): String? = runCatching {
        UserClimatePresets.delete(ctx, id)
        userPresets = UserClimatePresets.list(ctx)
        // delete убрал id и из «показывать на карточке» — синхронизируем локальный набор.
        cardPresets = UserClimatePresets.cardWithout(cardPresets, id)
        say("Пресет «$name» удалён")
        null
    }.getOrElse { "Не удалилось: ${it.message ?: it.javaClass.simpleName}" }

    /** Чипы карточки: только выбранные пользователем пресеты (готовые/). */
    val presetChips: List<ClimatePresetChip> = buildList {
        ClimatePreset.entries.forEach { preset ->
            if (UserClimatePresets.builtinCardId(preset) !in cardPresets) return@forEach
            val cmds = presetCommands(preset)
            add(
                ClimatePresetChip(
                    label = preset.label,
                    value = presetSummary(preset),
                    active = cmds.isEmpty(),
                    onClick = { applyPreset(preset) }
                )
            )
        }
        userPresets.forEach { p ->
            if (p.id !in cardPresets) return@forEach
            val cmds = userPresetCommands(p)
            add(
                ClimatePresetChip(
                    label = p.name,
                    value = presetDraft(p).summary(),
                    active = userPresetCommands(p).isEmpty(),
                    enabled = cmds.isNotEmpty(),
                    onClick = { applyUserPreset(p) },
                    onLongClick = { presetEditor = ClimatePresetEditor(p.id, presetDraft(p)) }
                )
            )
        }
    }
    val addPreset: () -> Unit = { presetEditor = ClimatePresetEditor(null, ClimatePresetDraft()) }

    @Composable
    fun ModeButton(b: ClimateCardButton, modifier: Modifier, height: Dp) {
        // Иконка и значение считаются от самой кнопки: растёт карточка — растёт кнопка.
        val side = height.value.coerceAtLeast(1f)
        ClimateButton(
            enabled = b.enabled,
            active = b.active,
            description = b.hint,
            reason = b.reason,
            modifier = modifier,
            onClick = {
                when (b.key) {
                    ClimateCardKey.FAN -> pressFan()
                    ClimateCardKey.AIRFLOW -> pressAirflow()
                    ClimateCardKey.AUTO -> {
                        ClimateCardModel.autoHint(state)?.let(::say)
                        send(b.command)
                    }
                    else -> send(b.command)
                }
                ClimateCardModel.powerHint(state)?.let(::say)
            },
            // Долгое нажатие — выбор списком (вентилятор/обдув) или все настройки.
            onLongClick = {
                when (b.key) {
                    ClimateCardKey.FAN, ClimateCardKey.AIRFLOW -> picker = b.key
                    else -> showMore = true
                }
            },
            onDisabledClick = {
                if (needsOwner && b.reason == ClimateAvailability.NO_CONTROL) showOwner = true
                else say(b.reason ?: b.hint)
            }
        ) { tint ->
            ClimateKeyContent(
                b, tint,
                icon = (side * 0.36f).coerceIn(22f, 60f).dp,
                valueSp = (side * 0.23f).coerceIn(14f, 34f),
                autoSp = (side * 0.30f).coerceIn(16f, 44f)
            )
        }
    }

    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(shape)
            .background(EvoGlassGradient)
            .border(1.dp, EvoLine.copy(alpha = 0.9f), shape)
            // Фон глотает тапы и ничего не делает: промах мимо кнопки не открывает
            // штатное меню (оно в «⋯»). Без долгого нажатия — нет ложных срабатываний.
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {}
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            // Полосу резервируем, только если есть что показать: тумблер включён, но
            // ни одного пресета не выбрано — место остаётся шапке и кнопкам.
            val s = climateScale(maxWidth.value, maxHeight.value, presetsOnCard && presetChips.isNotEmpty())
            val shown = s.keys.mapNotNull { k -> buttons.firstOrNull { it.key == k } }
            val footer = ClimateCardModel.footer(temp, shown)
            val pendingAlpha by animateFloatAsState(
                targetValue = if (pending) 0.8f else 1f,
                animationSpec = tween(EvoMotion.MEDIUM),
                label = "climatePending"
            )
            val gap = s.gap.dp

            @Composable
            fun Setpoint(height: Dp, sign: Dp) {
                Row(
                    Modifier.fillMaxWidth().height(height),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ClimateButton(
                        enabled = temp.canDown,
                        active = false,
                        description = "Температура ниже на 0,5°",
                        reason = temp.reason,
                        modifier = Modifier.width(sign).fillMaxHeight(),
                        onClick = { stepTemp(-1) },
                        onLongClick = { stepTemp(-1) },
                        onDisabledClick = {
                            if (needsOwner) showOwner = true else say(temp.reason ?: "минимум (LO)")
                        }
                    ) { tint -> Text("−", fontSize = s.signSp.sp, color = tint, fontWeight = FontWeight.Medium) }
                    Spacer(Modifier.width(gap))
                    // Тап по цифре — окно «⋯» (единственный путь, если ряд кнопок не влез).
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(onClickLabel = "Все настройки климата") { showMore = true },
                        contentAlignment = Alignment.Center
                    ) {
                        AnimatedContent(
                            targetState = tempText(temp.label),
                            transitionSpec = {
                                val up = (targetState.toDoubleOrNull() ?: 0.0) >=
                                    (initialState.toDoubleOrNull() ?: 0.0)
                                val dir = if (up) 1 else -1
                                ContentTransform(
                                    targetContentEnter = slideInVertically(tween(EvoMotion.MEDIUM)) { h ->
                                        dir * h / 3
                                    } + fadeIn(tween(EvoMotion.MEDIUM)),
                                    initialContentExit = slideOutVertically(tween(EvoMotion.FAST)) { h ->
                                        -dir * h / 3
                                    } + fadeOut(tween(EvoMotion.FAST)),
                                    sizeTransform = SizeTransform(clip = false)
                                )
                            },
                            label = "climateTarget"
                        ) { label ->
                            Row(verticalAlignment = Alignment.Bottom) {
                                Text(
                                    label,
                                    fontSize = s.tempSp.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = EvoFg.copy(alpha = pendingAlpha),
                                    style = TextStyle(fontFeatureSettings = "tnum"),
                                    maxLines = 1, softWrap = false
                                )
                                if (shownTarget != null && label != "LO" && label != "HI") {
                                    Text(
                                        "°C", fontSize = s.tempUnitSp.sp, color = EvoMuted,
                                        maxLines = 1, softWrap = false,
                                        modifier = Modifier.padding(start = 2.dp, bottom = (s.tempSp / 7f).dp)
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.width(gap))
                    ClimateButton(
                        enabled = temp.canUp,
                        active = false,
                        description = "Температура выше на 0,5°",
                        reason = temp.reason,
                        modifier = Modifier.width(sign).fillMaxHeight(),
                        onClick = { stepTemp(+1) },
                        onLongClick = { stepTemp(+1) },
                        onDisabledClick = {
                            if (needsOwner) showOwner = true else say(temp.reason ?: "максимум (HI)")
                        }
                    ) { tint -> Text("+", fontSize = s.signSp.sp, color = tint, fontWeight = FontWeight.Medium) }
                }
            }

            @Composable
            fun ModeGrid(modifier: Modifier, fillHeight: Boolean) {
                val items: List<GridItem> = shown.map { GridItem.Mode(it) } +
                    listOfNotNull(GridItem.EvoAuto.takeIf { s.evoAuto }) + GridItem.More
                Column(
                    modifier = modifier,
                    verticalArrangement = Arrangement.spacedBy(gap)
                ) {
                    items.chunked(s.perRow).forEach { row ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .then(if (fillHeight) Modifier.weight(1f) else Modifier),
                            horizontalArrangement = Arrangement.spacedBy(gap)
                        ) {
                            val cell = if (fillHeight) {
                                Modifier.weight(1f).fillMaxHeight()
                            } else {
                                Modifier.weight(1f).height(s.buttonH.dp)
                            }
                            row.forEach { item ->
                                if (item is GridItem.Mode) {
                                    ModeButton(item.button, cell, s.buttonH.dp)
                                } else if (item is GridItem.EvoAuto) {
                                    ClimateButton(
                                        enabled = true,
                                        active = evoAuto.enabled,
                                        description = ClimateCardModel.evoAutoLine(evoAuto),
                                        modifier = cell,
                                        onClick = ::toggleEvoAuto,
                                        onLongClick = { say(ClimateCardModel.evoAutoLine(evoAuto)) }
                                    ) { tint -> EvoAutoContent(evoAuto, tint, minOf(s.buttonW, s.buttonH)) }
                                } else {
                                    // Своей ячейки у «Авто EvoDeck» нет — его состояние видно на «⋯».
                                    val evoHere = evoAuto.enabled && !s.evoAuto
                                    ClimateButton(
                                        enabled = true,
                                        active = evoHere,
                                        description = "Все настройки климата" +
                                            if (evoHere) ". " + ClimateCardModel.evoAutoLine(evoAuto) else "",
                                        modifier = cell,
                                        onClick = { showMore = true },
                                        onLongClick = { showMore = true }
                                    ) { tint ->
                                        if (evoHere) EvoAutoContent(evoAuto, tint, minOf(s.buttonW, s.buttonH))
                                        else Text(
                                            "⋯", color = tint, fontWeight = FontWeight.SemiBold,
                                            fontSize = (minOf(s.buttonW, s.buttonH) * 0.42f).sp
                                        )
                                    }
                                }
                            }
                            // Пустые ячейки последнего ряда: кнопки не растягиваются на весь ряд.
                            repeat((s.perRow - row.size).coerceAtLeast(0)) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
            }

            if (s.horizontal) {
                // 6×2, 8×2: уставка слева (~40 %), кнопки — на всю правую часть.
                Row(
                    Modifier.fillMaxSize().padding(s.pad.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        Modifier.width(s.tempBlockW.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            Modifier.weight(1f).fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Setpoint(s.tempH.dp, s.signSize.dp)
                        }
                        if (s.presetRow) {
                            Spacer(Modifier.height((s.gap / 2f).dp))
                            ClimatePresetStrip(
                                chips = presetChips,
                                height = s.chipH,
                                notice = notice,
                                onAdd = addPreset
                            )
                        }
                    }
                    Spacer(Modifier.width(gap))
                    ModeGrid(Modifier.weight(1f).fillMaxHeight(), fillHeight = true)
                }
            } else {
                Column(Modifier.fillMaxSize().padding(s.pad.dp)) {
                    // Шапка: название, салон/режим (без кнопок — всё в «⋯»).
                    if (s.header) {
                        Row(
                            Modifier.fillMaxWidth().height(s.headerH.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            LineIcon(LineIcons.snow, EvoAccent, s.headerIcon.dp)
                            Spacer(Modifier.width(gap))
                            Text(
                                w.title, fontSize = s.titleSp.sp, fontWeight = FontWeight.SemiBold,
                                color = EvoFg, maxLines = 1
                            )
                            Spacer(Modifier.width(gap))
                            Text(
                                listOfNotNull(
                                    ClimateCardModel.cabinBadge(state.currentTemp, calibration),
                                    state.mode.takeIf { it != ClimateMode.UNKNOWN }?.label,
                                    ClimateCardModel.loopBadge(calibration),
                                    ClimateCardModel.outsideBadge(state)
                                ).joinToString(" · ").ifBlank { "нет данных" },
                                fontSize = s.statusSp.sp, color = EvoMuted,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Spacer(Modifier.height(gap))
                    }
                    Setpoint(s.tempH.dp, s.signSize.dp)
                    if (s.presetRow) {
                        Spacer(Modifier.height((s.gap / 2f).dp))
                        ClimatePresetStrip(
                            chips = presetChips,
                            height = s.chipH,
                            notice = notice,
                            onAdd = addPreset
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    ModeGrid(Modifier.fillMaxWidth(), fillHeight = false)
                    if (s.footer) {
                        Spacer(Modifier.height((s.gap / 2f).dp))
                        Text(
                            when {
                                notice != null -> notice!!
                                needsOwner -> "управление не разрешено · нажмите, чтобы разрешить"
                                footer != null -> footer
                                evoAuto.enabled -> ClimateCardModel.evoAutoLine(evoAuto)
                                else -> "долгое нажатие: выбор уровня и направления"
                            },
                            fontSize = s.footerSp.sp,
                            color = when {
                                notice != null -> EvoWarn
                                footer != null && shown.none { it.enabled } && !temp.canDown && !temp.canUp -> EvoWarn
                                else -> EvoMuted
                            },
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = needsOwner, role = Role.Button) { showOwner = true }
                        )
                    }
                }
            }
            // Нет ни полосы пресетов, ни нижней строки — показать причину/итог
            // поверх угла карточки: без тостов и без перекрытия нажатий.
            if (notice != null && !s.presetRow && !s.footer) {
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(s.pad.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        notice!!,
                        fontSize = (s.footerSp + 2f).sp,
                        color = EvoWarn,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(EvoBg.copy(alpha = 0.88f))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }

    if (showMore) {
        ClimateMoreDialog(
            buttons = buttons,
            footer = ClimateCardModel.footer(temp, buttons),
            air = listOfNotNull(ClimateCardModel.airLine(state), ClimateCardModel.powerHint(state)).joinToString("\n"),
            needsOwner = needsOwner,
            onDismiss = { showMore = false },
            button = { b -> ModeButton(b, Modifier.size(132.dp, 104.dp), 104.dp) },
            evoAuto = evoAuto,
            onEvoAuto = {
                // Окно разрешения открывается вместо «⋯», а не под ним.
                if (!evoAuto.enabled && ClimateControl.AIRFLOW !in confirmed) showMore = false
                toggleEvoAuto()
            },
            onPresets = { showMore = false; showPresets = true },
            onCalibration = { showMore = false; showCal = true },
            onTuning = { showMore = false; showTuning = true },
            onOwner = { showMore = false; showOwner = true },
            onOpenHvac = { showMore = false; onOpenHvac() }
        )
    }

    if (picker != null) {
        ClimatePickerDialog(
            key = picker!!,
            fan = shownState.fan,
            airflow = shownState.airflow,
            onFan = { level ->
                fanOverride = level
                send(ClimateCommands.fan(level))
                picker = null
            },
            onAirflow = { a ->
                setAirflow(a)
                picker = null
            },
            onDismiss = { picker = null }
        )
    }

    if (showOwner) {
        ClimateOwnerDialog(
            confirmed = confirmed,
            prefConfirmed = ClimateRuntime.ownerPref(ctx),
            busy = ownerBusy,
            error = ownerError,
            onDismiss = { if (!ownerBusy) { showOwner = false; ownerError = null } },
            onOpenHvac = { showOwner = false; ownerError = null; onOpenHvac() },
            onSet = { grant ->
                ownerBusy = true
                ownerError = null
                scope.launch {
                    val r = ClimateRuntime.setOwnerConfirmed(ctx, grant)
                    ownerBusy = false
                    when (r) {
                        is ClimateOwnerConfirm.Result.Ok -> {
                            showOwner = false
                            say(if (grant) "Управление климатом разрешено" else "Разрешение отозвано")
                        }
                        // Окно остаётся открытым и закрывает строку карточки: ошибку показываем в нём.
                        is ClimateOwnerConfirm.Result.Failed -> ownerError = "Не получилось: ${r.reason}"
                    }
                }
            }
        )
    }

    if (showCal) {
        ClimateCalibrationDialog(
            calibration = calibration,
            tuning = tuning,
            raw = rawState.currentTemp,
            target = shownTarget,
            machine = rawState.targetTemp,
            onSet = ::setCalibration,
            onDismiss = { showCal = false }
        )
    }

    if (showTuning) {
        // Показываем то, что человек выбирал; смещение уходит только в команду.
        val preview = shownTarget
            ?: rawState.targetTemp?.let { tuning.display(it) }
        ClimateTuningDialog(
            tuning = tuning,
            previewTarget = preview,
            onSet = { ClimateTuningRuntime.set(it) },
            onDismiss = { showTuning = false }
        )
    }

    if (showPresets) {
        AlertDialog(
            onDismissRequest = { showPresets = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
            modifier = Modifier.widthIn(max = 760.dp).padding(24.dp),
            title = { Text("Пресеты климата", color = EvoFg, fontSize = 26.sp) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    // Пресеты «по запросу»: полоса на карточке только при включённом тумблере.
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = TOUCH)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable(role = Role.Switch) {
                                presetsOnCard = !presetsOnCard
                                UserClimatePresets.setShowOnCard(ctx, presetsOnCard)
                            }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Показывать пресеты на карточке", fontSize = 22.sp, color = EvoFg)
                            Text(
                                "Выкл — пресеты только здесь, в «⋯».",
                                fontSize = 18.sp, color = EvoMuted
                            )
                        }
                        Switch(
                            checked = presetsOnCard,
                            onCheckedChange = {
                                presetsOnCard = it
                                UserClimatePresets.setShowOnCard(ctx, it)
                            }
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Готовые", fontSize = 22.sp, color = EvoFg, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Несколько подтверждённых команд по очереди. Недоступное " +
                            "для текущих данных пропускается.",
                        fontSize = 18.sp,
                        color = EvoMuted
                    )
                    Spacer(Modifier.height(8.dp))
                    ClimatePreset.entries.forEach { preset ->
                        val cmds = presetCommands(preset)
                        val cid = UserClimatePresets.builtinCardId(preset)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                enabled = cmds.isNotEmpty(),
                                modifier = Modifier.weight(1f).heightIn(min = TOUCH),
                                onClick = {
                                    showPresets = false
                                    applyPreset(preset)
                                }
                            ) {
                                Column {
                                    Text(
                                        preset.label,
                                        fontSize = 24.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (cmds.isEmpty()) EvoMuted else EvoAccent
                                    )
                                    Text(
                                        if (cmds.isEmpty()) {
                                            "нет доступных команд"
                                        } else {
                                            cmds.joinToString(" · ") { it.control.label }
                                        },
                                        fontSize = 18.sp,
                                        color = EvoMuted
                                    )
                                }
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Switch(
                                    checked = cid in cardPresets,
                                    onCheckedChange = {
                                        cardPresets = UserClimatePresets.toggleCardVisible(cardPresets, cid)
                                        UserClimatePresets.setCardVisible(ctx, cardPresets)
                                    }
                                )
                                Text("На карточке", fontSize = 13.sp, color = EvoMuted)
                            }
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    Text("Мои пресеты", fontSize = 22.sp, color = EvoFg, fontWeight = FontWeight.SemiBold)
                    if (userPresets.isEmpty()) {
                        Text(
                            "Пока нет. Нажмите «Новый пресет», чтобы собрать набор из " +
                                "температуры, вентилятора, обдува, A/C, AUTO и обдува стекла.",
                            fontSize = 18.sp, color = EvoMuted
                        )
                    }
                    userPresets.forEach { p ->
                        val cmds = userPresetCommands(p)
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                enabled = cmds.isNotEmpty(),
                                modifier = Modifier.weight(1f).heightIn(min = TOUCH),
                                onClick = {
                                    showPresets = false
                                    applyUserPreset(p)
                                }
                            ) {
                                Column {
                                    Text(
                                        p.name,
                                        fontSize = 24.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (cmds.isEmpty()) EvoMuted else EvoAccent
                                    )
                                    Text(
                                        if (cmds.isEmpty()) "нет доступных команд"
                                        else cmds.joinToString(" · ") { it.control.label },
                                        fontSize = 18.sp, color = EvoMuted
                                    )
                                }
                            }
                            TextButton(
                                modifier = Modifier.heightIn(min = TOUCH),
                                onClick = {
                                    showPresets = false
                                    presetEditor = ClimatePresetEditor(p.id, presetDraft(p))
                                }
                            ) { Text("Изменить", fontSize = 18.sp, color = EvoAccent) }
                            TextButton(
                                modifier = Modifier.heightIn(min = TOUCH),
                                onClick = { deleteUserPreset(p.id, p.name)?.let(::say) }
                            ) { Text("Удалить", fontSize = 18.sp, color = EvoWarn) }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Switch(
                                    checked = p.id in cardPresets,
                                    onCheckedChange = {
                                        cardPresets = UserClimatePresets.toggleCardVisible(cardPresets, p.id)
                                        UserClimatePresets.setCardVisible(ctx, cardPresets)
                                    }
                                )
                                Text("На карточке", fontSize = 13.sp, color = EvoMuted)
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    TextButton(
                        modifier = Modifier.heightIn(min = TOUCH),
                        onClick = {
                            showPresets = false
                            addPreset()
                        }
                    ) {
                        Text("＋ Новый пресет", fontSize = 22.sp, color = EvoAccent, fontWeight = FontWeight.SemiBold)
                    }
                }
            },
            confirmButton = {
                TextButton(modifier = Modifier.heightIn(min = TOUCH), onClick = { showPresets = false }) {
                    Text("Закрыть", color = EvoAccent, fontSize = 20.sp)
                }
            }
        )
    }

    presetEditor?.let { ed ->
        ClimatePresetDialog(
            draft = ed.draft,
            editing = ed.id != null,
            onSave = { d -> savePresetEditor(ed.id, d) },
            onDelete = ed.id?.let { id -> { deleteUserPreset(id, ed.draft.name) } },
            onDismiss = { presetEditor = null }
        )
    }
}

/**
 * Выбор вентилятора/обдува списком — по долгому нажатию на кнопку карточки.
 * Крупные цели, текущее значение подсвечено; выбор отправляется сразу.
 */
@Composable
private fun ClimatePickerDialog(
    key: ClimateCardKey,
    fan: Int?,
    airflow: Airflow?,
    onFan: (Int) -> Unit,
    onAirflow: (Airflow) -> Unit,
    onDismiss: () -> Unit
) {
    val fanMode = key == ClimateCardKey.FAN
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (fanMode) "Вентилятор" else "Обдув",
                color = EvoFg, fontSize = 26.sp, fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(GAP)) {
                Text(
                    if (fanMode) "Уровень: ${fan ?: "—"}" else "Направление: ${airflow?.label ?: "—"}",
                    fontSize = 20.sp, color = EvoMuted
                )
                if (fanMode) {
                    (ClimateLimits.FAN_MIN..ClimateLimits.FAN_MAX).chunked(5).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                            row.forEach { level ->
                                PickerChoice(selected = fan == level, onClick = { onFan(level) }) {
                                    Text(
                                        "$level", fontSize = 30.sp,
                                        color = if (fan == level) EvoAccent else EvoFg,
                                        fontWeight = if (fan == level) FontWeight.SemiBold else FontWeight.Normal
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Airflow.CYCLE.forEach { a ->
                        PickerChoice(
                            selected = airflow == a,
                            width = 360.dp,
                            onClick = { onAirflow(a) }
                        ) {
                            Text(
                                a.label, fontSize = 24.sp,
                                color = if (airflow == a) EvoAccent else EvoFg,
                                fontWeight = if (airflow == a) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.heightIn(min = TOUCH), onClick = onDismiss) {
                Text("Закрыть", color = EvoMuted, fontSize = 20.sp)
            }
        }
    )
}

@Composable
private fun PickerChoice(
    selected: Boolean,
    width: Dp = 96.dp,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = Modifier
            .size(width = width, height = TOUCH)
            .clip(shape)
            .background(if (selected) EvoAccent.copy(alpha = 0.22f) else EvoFg.copy(alpha = 0.08f))
            .border(1.dp, if (selected) EvoAccent.copy(alpha = 0.5f) else EvoLine, shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { content() }
}

/**
 * Окно «⋯»: все элементы климата крупно (включая забор воздуха и подогрев —
 * они недоступны, но видно почему), пресеты, калибровка, разрешение и штатное меню.
 */
@Composable
private fun ClimateMoreDialog(
    buttons: List<ClimateCardButton>,
    footer: String?,
    air: String,
    needsOwner: Boolean,
    onDismiss: () -> Unit,
    button: @Composable (ClimateCardButton) -> Unit,
    evoAuto: EvoAutoView,
    onEvoAuto: () -> Unit,
    onPresets: () -> Unit,
    onCalibration: () -> Unit,
    onTuning: () -> Unit,
    onOwner: () -> Unit,
    onOpenHvac: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.widthIn(max = 760.dp).padding(24.dp),
        title = { Text("Климат", color = EvoFg, fontSize = 28.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (needsOwner || footer != null) {
                    Text(
                        if (needsOwner) "управление не разрешено — «Разрешение» ниже" else footer.orEmpty(),
                        fontSize = 18.sp, color = EvoWarn
                    )
                    Spacer(Modifier.height(GAP))
                }
                if (air.isNotEmpty()) {
                    Text(air, fontSize = 18.sp, color = EvoMuted)
                    Spacer(Modifier.height(GAP))
                }
                buttons.chunked(4).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                        row.forEach { b ->
                            Column(
                                Modifier.width(132.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                button(b)
                                Text(
                                    b.key.label,
                                    fontSize = ClimateCardDims.VALUE_SP.sp,
                                    color = if (b.enabled) EvoFg else EvoMuted,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(GAP))
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = TOUCH)
                        .clip(RoundedCornerShape(14.dp))
                        .background(EvoFg.copy(alpha = 0.06f))
                        .clickable(role = Role.Switch) { onEvoAuto() }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Авто EvoDeck", fontSize = ClimateCardDims.SHEET_LABEL_SP.sp, color = EvoFg)
                        Text(
                            if (evoAuto.enabled) ClimateCardModel.evoAutoLine(evoAuto)
                            else "Сам выбирает обдув: лицо, ноги или вместе. Работает, когда штатный AUTO выключен.",
                            fontSize = 18.sp, color = EvoMuted
                        )
                    }
                    Spacer(Modifier.width(GAP))
                    Switch(checked = evoAuto.enabled, onCheckedChange = { onEvoAuto() })
                }
                Spacer(Modifier.height(GAP))
                listOf(
                    "Пресеты и их показ" to onPresets,
                    "Датчик салона: показ и компенсация" to onCalibration,
                    "Смещение уставки (±10°)" to onTuning,
                    "Разрешение управления" to onOwner,
                    "Штатное меню климата" to onOpenHvac
                ).chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                        pair.forEach { (label, action) ->
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = TOUCH)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(EvoAccent.copy(alpha = 0.12f))
                                    .clickable(role = Role.Button) { action() },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    label, fontSize = ClimateCardDims.SHEET_LABEL_SP.sp, color = EvoAccent,
                                    fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 12.dp)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(GAP))
                }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.heightIn(min = TOUCH), onClick = onDismiss) {
                Text("Закрыть", color = EvoAccent, fontSize = 22.sp)
            }
        }
    )
}

/**
 * Датчик салона по внешнему термометру. Два независимых слоя: поправка показа (цифра на экране) и
 * компенсация уставки в HVAC (по умолчанию выключена). Тексты — [ClimateCardModel].
 */
@Composable
private fun ClimateCalibrationDialog(
    calibration: ClimateCalibration,
    tuning: ClimateTuning,
    raw: Double?,
    target: Double?,
    machine: Double?,
    onSet: (ClimateCalibration) -> Unit,
    onDismiss: () -> Unit
) {
    fun deg(v: Double?) = v?.let { "%.1f°".format(it) } ?: "—"
    // Показания термометра; пока не тронули — текущая исправленная температура.
    var typed by remember { mutableStateOf<Double?>(null) }
    val real = typed ?: calibration.apply(raw)?.let { ClimateMath.snap(it) }
    val problem = ClimateCalibration.measureError(raw, real)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Датчик салона", color = EvoFg, fontSize = 24.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Поставьте показания термометра у головы и запишите замер. Он действует " +
                        "${ClimateCalibration.FRESH_MS / 60_000} минут: ошибка датчика меняется. " +
                        "Сейчас: ${calibration.live.condition.label}.",
                    fontSize = 18.sp, color = EvoMuted
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Термометр", fontSize = 20.sp, color = EvoMuted, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = real != null, modifier = Modifier.size(TOUCH),
                        onClick = { typed = real?.minus(ClimateCalibration.STEP) }
                    ) { Text("−", fontSize = 32.sp, color = EvoAccent) }
                    Text(
                        deg(real), fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                        textAlign = TextAlign.Center, modifier = Modifier.width(120.dp)
                    )
                    TextButton(
                        enabled = real != null, modifier = Modifier.size(TOUCH),
                        onClick = { typed = real?.plus(ClimateCalibration.STEP) }
                    ) { Text("+", fontSize = 32.sp, color = EvoAccent) }
                }
                if (raw != null && real != null) {
                    val low = ClimateMath.snap(raw) + ClimateCalibration.MIN_OFFSET
                    val high = ClimateMath.snap(raw) + ClimateCalibration.MAX_OFFSET
                    Slider(
                        value = real.coerceIn(low, high).toFloat(),
                        onValueChange = { typed = ClimateMath.snap(it.toDouble()) },
                        valueRange = low.toFloat()..high.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = EvoAccent, activeTrackColor = EvoAccent, inactiveTrackColor = EvoLine
                        ),
                        modifier = Modifier.fillMaxWidth().heightIn(min = TOUCH)
                    )
                }
                TextButton(
                    enabled = problem == null,
                    modifier = Modifier.heightIn(min = TOUCH),
                    onClick = {
                        calibration.withPoint(raw, real, System.currentTimeMillis())?.let(onSet)
                        typed = null
                    }
                ) {
                    Text(
                        problem?.replaceFirstChar { it.uppercase() } ?: "Записать замер",
                        fontSize = 20.sp, color = if (problem == null) EvoAccent else EvoMuted
                    )
                }
                Spacer(Modifier.height(GAP))
                Text(
                    "1. Поправка показа датчика — только цифра на экране",
                    fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg
                )
                Text(ClimateCardModel.displayLine(raw, calibration), fontSize = 18.sp, color = EvoFg)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Вручную", fontSize = 20.sp, color = EvoMuted, modifier = Modifier.weight(1f))
                    TextButton(
                        modifier = Modifier.size(TOUCH),
                        onClick = { onSet(calibration.withOffset(calibration.displayOffsetC - ClimateCalibration.STEP)) }
                    ) { Text("−", fontSize = 32.sp, color = EvoAccent) }
                    Text(
                        "%+.1f°".format(calibration.displayOffsetC),
                        fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                        textAlign = TextAlign.Center, modifier = Modifier.width(120.dp)
                    )
                    TextButton(
                        modifier = Modifier.size(TOUCH),
                        onClick = { onSet(calibration.withOffset(calibration.displayOffsetC + ClimateCalibration.STEP)) }
                    ) { Text("+", fontSize = 32.sp, color = EvoAccent) }
                }
                Spacer(Modifier.height(GAP))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "2. Компенсация уставки в HVAC — только то, что уходит в машину",
                        fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = EvoFg, modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = calibration.loopEnabled,
                        onCheckedChange = { onSet(calibration.copy(loopEnabled = it)) }
                    )
                }
                Text(
                    ClimateCardModel.loopLine(target, machine, tuning, calibration),
                    fontSize = 18.sp, color = EvoFg
                )
                if (!calibration.loopEnabled) {
                    val ready = calibration.loop(enabled = true)
                    Text(
                        if (ready.applied) "Замеров сейчас достаточно для ${"%+.1f°".format(ready.compensationC)}."
                        else "Включить можно, но сейчас не сработает: ${ready.reason.text}.",
                        fontSize = 18.sp, color = EvoMuted
                    )
                }
                Text(
                    "Опыт. Помогает, только если климат машины сам верит этому датчику, — сначала проверьте " +
                        "термометром. Стало хуже — выключите.",
                    fontSize = 18.sp, color = EvoMuted
                )
                Spacer(Modifier.height(6.dp))
                listOf(17.0, 22.0, 32.0).forEach { t ->
                    Text(
                        "Выбрали ${"%.0f".format(t)}° → в машину ${deg(tuning.wire(t))}" +
                            if (tuning.shiftC != 0.0 && tuning.limited(t)) " (предел)" else "",
                        fontSize = 18.sp, color = EvoFg
                    )
                }
                if (tuning.biasC != 0.0) {
                    Text(
                        "Сюда входит и «Смещение уставки» ${tuning.biasLabel}: если оно было поставлено из-за " +
                            "этого же датчика, обнулите его.",
                        fontSize = 18.sp, color = EvoAccent
                    )
                }
                TextButton(
                    modifier = Modifier.heightIn(min = TOUCH),
                    onClick = { typed = null; onSet(ClimateCalibration()) }
                ) { Text("Сбросить всё: замеры, поправку показа и компенсацию", color = EvoMuted, fontSize = 20.sp) }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.heightIn(min = TOUCH), onClick = onDismiss) {
                Text("Готово", color = EvoAccent, fontSize = 20.sp)
            }
        }
    )
}

/**
 * «Настройка уставки»: смещение отправки и мёртвая зона подтверждения.
 * Крупные элементы как на карточке; значения сохраняются в SharedPreferences
 * ([ClimateTuningRuntime]) и сразу применяются к следующим командам.
 */
@Composable
private fun ClimateTuningDialog(
    tuning: ClimateTuning,
    previewTarget: Double?,
    onSet: (ClimateTuning) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Смещение уставки и гистерезис", color = EvoFg, fontSize = 24.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Это НЕ калибровка датчика салона. Смещение прибавляется к " +
                        "температуре, которую вы выбрали на карточке, только при отправке " +
                        "в HVAC: выбрали 22.0, смещение +2.0 → в машину уйдёт 24.0, " +
                        "а на карточке останется 22.0. Диапазон −10…+10 °C, шаг 0.5. " +
                        "Гистерезис — мёртвая зона показаний: джиттер меньше него не " +
                        "двигает цифру; это не сдвиг температуры.",
                    fontSize = 18.sp, color = EvoMuted
                )
                Spacer(Modifier.height(GAP))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Смещение", fontSize = 20.sp, color = EvoMuted, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = tuning.canStepBias(-1),
                        modifier = Modifier.size(TOUCH),
                        onClick = { onSet(tuning.stepBias(-1)) }
                    ) {
                        Text(
                            "−", fontSize = 32.sp,
                            color = if (tuning.canStepBias(-1)) EvoAccent else EvoMuted
                        )
                    }
                    Text(
                        "%+.1f °C".format(tuning.biasC),
                        fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.width(150.dp)
                    )
                    TextButton(
                        enabled = tuning.canStepBias(+1),
                        modifier = Modifier.size(TOUCH),
                        onClick = { onSet(tuning.stepBias(+1)) }
                    ) {
                        Text(
                            "+", fontSize = 32.sp,
                            color = if (tuning.canStepBias(+1)) EvoAccent else EvoMuted
                        )
                    }
                }
                Slider(
                    value = tuning.biasC.toFloat(),
                    onValueChange = { onSet(tuning.withBias(it.toDouble())) },
                    valueRange = ClimateTuning.MIN_BIAS_C.toFloat()..ClimateTuning.MAX_BIAS_C.toFloat(),
                    steps = ((ClimateTuning.MAX_BIAS_C - ClimateTuning.MIN_BIAS_C) /
                        ClimateTuning.STEP_C).toInt() - 1,
                    colors = SliderDefaults.colors(
                        thumbColor = EvoAccent,
                        activeTrackColor = EvoAccent,
                        inactiveTrackColor = EvoLine
                    ),
                    modifier = Modifier.fillMaxWidth().heightIn(min = TOUCH)
                )
                Row(Modifier.fillMaxWidth()) {
                    Text("−10 °C", fontSize = 15.sp, color = EvoMuted)
                    Spacer(Modifier.weight(1f))
                    Text("0", fontSize = 15.sp, color = EvoMuted)
                    Spacer(Modifier.weight(1f))
                    Text("+10 °C", fontSize = 15.sp, color = EvoMuted)
                }
                val wire = tuning.wire(previewTarget)
                Text(
                    if (previewTarget != null && wire != null) {
                        "Выбрали ${ClimateMath.label(previewTarget)} °C → в HVAC уходит " +
                            "${ClimateMath.label(wire)} °C" +
                            if (tuning.loopC != 0.0) " (вместе с датчиком ${"%+.1f".format(tuning.loopC)})" else ""
                    } else {
                        "Уставка сейчас неизвестна — смещение применится к следующей команде"
                    },
                    fontSize = 18.sp, color = EvoFg
                )
                Spacer(Modifier.height(GAP))
                Text("Гистерезис (мёртвая зона показаний, не сдвиг)", fontSize = 20.sp, color = EvoMuted)
                Spacer(Modifier.height(GAP / 2))
                ClimateTuning.DEADBANDS_C.chunked(3).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(GAP)) {
                        row.forEach { d ->
                            val active = tuning.deadbandC == d
                            Box(
                                Modifier
                                    .weight(1f)
                                    .heightIn(min = TOUCH)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(
                                        if (active) EvoAccent.copy(alpha = 0.18f)
                                        else EvoFg.copy(alpha = 0.06f)
                                    )
                                    .border(
                                        1.dp,
                                        if (active) EvoAccent else EvoLine,
                                        RoundedCornerShape(14.dp)
                                    )
                                    .clickable(role = Role.Button) { onSet(tuning.withDeadband(d)) },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "%.1f °C".format(d),
                                    fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
                                    color = if (active) EvoAccent else EvoFg
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(GAP / 2))
                }
                Spacer(Modifier.height(GAP / 2))
                TextButton(
                    modifier = Modifier.heightIn(min = TOUCH),
                    onClick = { onSet(ClimateTuning()) }
                ) {
                    Text("Сбросить (0 °C · 0,5 °C)", color = EvoMuted, fontSize = 20.sp)
                }
            }
        },
        confirmButton = {
            TextButton(modifier = Modifier.heightIn(min = TOUCH), onClick = onDismiss) {
                Text("Готово", color = EvoAccent, fontSize = 20.sp)
            }
        }
    )
}

/**
 * «Настройки климата»: разрешение владельца на команды HVAC (запись/удаление
 * файла подтверждений через локальный ADB) и запасной вход в штатное меню.
 */
@Composable
private fun ClimateOwnerDialog(
    confirmed: Set<ClimateControl>,
    prefConfirmed: Boolean,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onOpenHvac: () -> Unit,
    onSet: (Boolean) -> Unit
) {
    val ui = ClimateOwnerConfirm.uiState(confirmed, prefConfirmed)
    val granted = ui == ClimateOwnerConfirm.UiState.CONFIRMED
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Управление климатом", color = EvoFg, fontSize = 24.sp) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Сейчас: ${ui.label}",
                    fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                    color = if (granted) EvoAccent else EvoWarn
                )
                if (confirmed.isNotEmpty()) {
                    Text(
                        "Разрешено: " + confirmed.joinToString { it.label },
                        fontSize = 18.sp, color = EvoMuted
                    )
                }
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(error, fontSize = 20.sp, color = EvoWarn)
                }
                Spacer(Modifier.height(10.dp))
                Text(ClimateOwnerConfirm.WARNING, fontSize = 18.sp, color = EvoMuted)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Будут разрешены: " + ClimateOwnerConfirm.TOKENS.joinToString(" "),
                    fontSize = 18.sp, color = EvoMuted
                )
                Spacer(Modifier.height(10.dp))
                TextButton(onClick = onOpenHvac, enabled = !busy, modifier = Modifier.heightIn(min = TOUCH)) {
                    Text("Открыть штатное меню климата", color = EvoAccent, fontSize = 20.sp)
                }
                if (busy) Text("Выполняется через локальный ADB…", fontSize = 18.sp, color = EvoMuted)
            }
        },
        confirmButton = {
            if (granted) {
                TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TOUCH), onClick = { onSet(false) }) {
                    Text("Отозвать разрешение", color = EvoWarn, fontSize = 20.sp)
                }
            } else {
                TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TOUCH), onClick = { onSet(true) }) {
                    Text("Разрешить на мой риск", color = EvoAccent, fontSize = 20.sp)
                }
            }
        },
        dismissButton = {
            Row {
                if (!granted && confirmed.isNotEmpty()) {
                    TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TOUCH), onClick = { onSet(false) }) {
                        Text("Отозвать", color = EvoWarn, fontSize = 20.sp)
                    }
                }
                TextButton(enabled = !busy, modifier = Modifier.heightIn(min = TOUCH), onClick = onDismiss) {
                    Text("Закрыть", color = EvoMuted, fontSize = 20.sp)
                }
            }
        }
    )
}

/** Иконка + короткое значение под ней для кнопки режима. */
@Composable
private fun EvoAutoContent(v: EvoAutoView, tint: Color, side: Float) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            "EvoDeck", fontSize = (side * 0.17f).coerceIn(13f, 24f).sp, color = tint,
            fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false
        )
        Text(
            ClimateCardModel.evoAutoShort(v), fontSize = (side * 0.21f).coerceIn(14f, 30f).sp, color = tint,
            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun ClimateKeyContent(
    b: ClimateCardButton,
    tint: Color,
    icon: Dp,
    valueSp: Float,
    autoSp: Float
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        when (b.key) {
            ClimateCardKey.POWER -> LineIcon(LineIcons.power, tint, icon)
            ClimateCardKey.AUTO -> Text("A", fontSize = autoSp.sp, color = tint, fontWeight = FontWeight.SemiBold)
            ClimateCardKey.AIRFLOW -> LineIcon(ClimateIcons.airflow, tint, icon)
            ClimateCardKey.RECIRC -> LineIcon(ClimateIcons.recirc, tint, icon)
            ClimateCardKey.HEAT -> LineIcon(ClimateIcons.heat, tint, icon)
            ClimateCardKey.FAN -> LineIcon(ClimateIcons.fan, tint, icon)
            ClimateCardKey.AC -> LineIcon(LineIcons.snow, tint, icon)
            ClimateCardKey.DEFROST -> LineIcon(ClimateIcons.defrost, tint, icon)
            ClimateCardKey.REAR_DEFROST -> LineIcon(ClimateIcons.rearDefrost, tint, icon)
        }
        val v = when (b.key) {
            ClimateCardKey.AIRFLOW, ClimateCardKey.FAN,
            ClimateCardKey.POWER, ClimateCardKey.REAR_DEFROST -> b.value
            else -> ""
        }
        if (v.isNotBlank() && v != "—") {
            Text(
                v, fontSize = valueSp.sp, color = tint,
                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Кнопка режима. Недоступная — с явной меткой-замком и читаемым (не
 * полупрозрачным) цветом; короткое нажатие ничего не шлёт, а объясняет причину,
 * долгое — подсказка ([onLongClick]), чтобы не было «молча ничего».
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ClimateButton(
    enabled: Boolean,
    active: Boolean,
    description: String,
    reason: String? = null,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** Тап по недоступной кнопке; null — как долгое нажатие (подсказка). */
    onDisabledClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier.size(TOUCH),
    content: @Composable (Color) -> Unit
) {
    val bg by animateColorAsState(
        when {
            active && enabled -> EvoAccent.copy(alpha = 0.22f)
            active -> EvoAccent.copy(alpha = 0.10f)
            else -> EvoFg.copy(alpha = if (enabled) 0.08f else 0.03f)
        },
        animationSpec = tween(EvoMotion.COLOR_MS), label = "climateBtnBg"
    )
    // Недоступное — EvoMuted без доп. прозрачности (контраст ≥ 4.5:1 на тёмном фоне).
    val tint by animateColorAsState(
        when {
            !enabled && active -> EvoAccent.copy(alpha = 0.8f)
            !enabled -> EvoMuted
            active -> EvoAccent
            else -> EvoFg
        },
        animationSpec = tween(EvoMotion.COLOR_MS), label = "climateBtnTint"
    )
    val edge = when {
        active -> EvoAccent.copy(alpha = if (enabled) 0.45f else 0.25f)
        enabled -> EvoLine
        else -> EvoLine.copy(alpha = 0.5f)
    }
    val shape = RoundedCornerShape(18.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction, EvoMotion.PRESS_BUTTON)
    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clip(shape)
            .background(bg)
            .border(1.dp, edge, shape)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                // Недоступная кнопка на короткий тап тоже объясняет причину.
                onClick = { if (enabled) onClick() else (onDisabledClick ?: onLongClick)() },
                onLongClick = onLongClick
            )
            .semantics {
                contentDescription = if (enabled) description
                else "$description, ${reason ?: ClimateAvailability.NO_CONTROL}"
            },
        contentAlignment = Alignment.Center
    ) {
        content(tint)
        if (!enabled) {
            LineIcon(
                ClimateIcons.lock, EvoMuted,
                ClimateCardDims.LOCK_ICON_DP.dp,
                Modifier.align(Alignment.TopEnd).padding(6.dp)
            )
        }
    }
}

/** Уставка всегда с одним знаком после запятой: «23.0», ширина не скачет. */
private fun tempText(label: String): String =
    label.toDoubleOrNull()?.let { "%.1f".format(Locale.ROOT, it) } ?: label

/** Новый пресет → черновик диалога. */
private fun presetDraft(p: UserClimatePreset) = ClimatePresetDraft(
    name = p.name,
    tempC = p.temp,
    fan = p.fan,
    airflow = p.airflow,
    ac = p.ac,
    auto = p.auto,
    defrost = p.defrost
)

/** Черновик диалога → пресет; пустой id хранилище заменит новым. */
private fun userPresetOf(id: String?, d: ClimatePresetDraft) = UserClimatePreset(
    id = id.orEmpty(),
    name = d.name,
    temp = d.tempC,
    fan = d.fan,
    airflow = d.airflow,
    ac = d.ac,
    auto = d.auto,
    defrost = d.defrost
)

/** Короткая подпись встроенного пресета для чипа. */
private fun presetSummary(preset: ClimatePreset): String = when (preset) {
    ClimatePreset.DEFROST -> "стекло · макс"
    ClimatePreset.COMFORT -> "22° · A/C · вент 3"
    ClimatePreset.ECO -> "24° · A/C · вент 2"
}

/** Линейные иконки климата 24×24 в стиле LineIcons. */
internal object ClimateIcons {
    private fun svg(vararg d: String): Path = Path().apply {
        d.forEach { addPath(PathParser().parsePathString(it).toPath()) }
    }

    val heat by lazy {
        svg(
            "M12 3.5c3 3.2 5 5.9 5 9.2a5 5 0 0 1-10 0c0-1.9.8-3.4 2-4.7.2 1.6 1 2.6 2.2 3 0-2.6-.2-4.8.8-7.5z"
        )
    }
    val fan by lazy {
        svg(
            "M12 10.2c-.6-2.6-.3-5.1 1.6-6.2 2.3-1.3 4.2 1.4 2.6 3.5-1 1.3-2.6 2-4.2 2.7",
            "M13.6 13c2.5.8 4.5 2.4 4.4 4.6-.1 2.6-3.4 2.9-4.4.4-.6-1.5-.4-3.3 0-5",
            "M10.5 12.8c-1.9 1.8-4.3 2.8-6.2 1.6-2.2-1.4-.8-4.4 1.8-4 1.6.2 3 1.3 4.4 2.4"
        ).apply { addOval(androidx.compose.ui.geometry.Rect(androidx.compose.ui.geometry.Offset(12f, 12f), 1.6f)) }
    }
    val airflow by lazy {
        svg(
            "M4 8.5h9.5a2.5 2.5 0 1 0-2.5-2.5",
            "M4 12h14a2.5 2.5 0 1 1-2.5 2.5",
            "M4 15.5h6.5a2.2 2.2 0 1 1-2.2 2.2"
        )
    }
    /** Забор воздуха: стрелка по кругу (рециркуляция). */
    val recirc by lazy {
        svg(
            "M6.5 12a5.5 5.5 0 0 1 9.6-3.7",
            "M16.6 5v3.6H13",
            "M17.5 12a5.5 5.5 0 0 1-9.6 3.7",
            "M7.4 19v-3.6H11"
        )
    }
    /** Лобовое стекло с волнами обдува. */
    val defrost by lazy {
        svg(
            "M5 5.5h14l-1.4 8.2a2 2 0 0 1-2 1.7H8.4a2 2 0 0 1-2-1.7z",
            "M7.5 18.5c1.5 1 2.5 1 4 0s2.5-1 4 0"
        )
    }

    /** Заднее стекло с нитями обогрева + зеркала (обогрев включается вместе). */
    val rearDefrost by lazy {
        svg(
            // заднее стекло (широкий прямоугольник со скруглением)
            "M6 6.5h12a1.5 1.5 0 0 1 1.5 1.5v8a1.5 1.5 0 0 1-1.5 1.5H6A1.5 1.5 0 0 1 4.5 16V8A1.5 1.5 0 0 1 6 6.5z",
            // три нити накала (волны обогрева)
            "M8.2 9.2c1 1 .9 2 0 3s-1 2 0 3",
            "M12 9.2c1 1 .9 2 0 3s-1 2 0 3",
            "M15.8 9.2c1 1 .9 2 0 3s-1 2 0 3"
        )
    }
    /** Замок: явная метка «недоступно» на кнопке. */
    val lock by lazy {
        svg(
            "M6.5 11h11v8.5h-11z",
            "M9 11V8.2a3 3 0 0 1 6 0V11"
        )
    }
}
