package com.evolute.evodeck.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.ShellResult
import com.evolute.evodeck.core.cluster.ClusterDim
import com.evolute.evodeck.core.dim.ScreenDim
import com.evolute.evodeck.core.quick.BrightnessSlot
import com.evolute.evodeck.core.quick.BrightnessWrite
import com.evolute.evodeck.core.quick.QuickToggles
import com.evolute.evodeck.core.quick.State as QuickState
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Сколько раз автоматически повторить ensureAdb после ошибки (дальше — по тапу). */
private const val ADB_AUTO_RETRIES = 3
private const val ADB_RETRY_MS = 5_000L

/**
 * Виджет быстрых тумблеров: Wi-Fi, Bluetooth, ADB по TCP и три регулятора в одной строке.
 *
 * Слева — приборка ([ClusterDim], прямой binder, 10…100). Справа — «Затемнение» ([ScreenDim]:
 * чёрный слой 0…90 %, 0 — выкл; потолок [ScreenDim.MAX_PERCENT] не даёт затемнить экран полностью).
 * Тот же слой, что и в «Обслуживании → Затемнение → Экран ГУ», с общими prefs `evodeck_dim`; ночной
 * режим здесь пока не настраивается. Отдельной плашки яркости ГУ нет: яркость экрана задаётся
 * затемнением и штатной системой. У каждого регулятора своя очередь и ошибка ([BrightnessSlot]);
 * состояние ADB и чтение плиток их не блокируют.
 *
 * ADB поднимается сам через [AdbShell.ensureAdb] в IO; ошибки показываются текстом
 * внизу карточки и не роняют экран. Клик по плитке — переключить. ADB только
 * включается (с подтверждением: перезапуск adbd рвёт текущие сессии); выключить
 * нельзя — без TCP-порта EvoDeck теряет root ([QuickToggles.adbTap]).
 * Долгое нажатие — режим правки.
 *
 * После ошибки ensureAdb — до [ADB_AUTO_RETRIES] автоповторов через [ADB_RETRY_MS].
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun QuickTogglesWidget(w: HomeWidget, onLongClick: () -> Unit) {
    val ctx = LocalContext.current
    val adbShell = remember { AdbShell(ctx) }
    val scope = rememberCoroutineScope()

    var adb by remember { mutableStateOf<Adb?>(null) }
    var state by remember { mutableStateOf(QuickState()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var confirmAdb by remember { mutableStateOf(false) }
    var adbInfo by remember { mutableStateOf(false) }

    // Яркость приборки и затемнение ГУ: два независимых регулятора, ADB плиток им не нужен.
    var cluster by remember { mutableStateOf(BrightnessSlot(min = ClusterDim.SLIDER_MIN_PERCENT)) }
    var dim by remember { mutableStateOf(BrightnessSlot(min = ScreenDim.MIN_PERCENT, max = ScreenDim.MAX_PERCENT)) }

    // Перезагрузка идёт через LaunchedEffect: корутина отменяется при уходе виджета.
    var reloadAt by remember { mutableStateOf(0) }
    var reloadDelay by remember { mutableStateOf(0L) }
    // Автоповтор после неудачного ensureAdb (первый запуск после апдейта, DoIP не успел):
    // ограниченно, пока виджет на экране; успех сбрасывает счётчик.
    var autoRetries by remember { mutableStateOf(0) }

    suspend fun load() {
        loading = true
        val wait = reloadDelay
        reloadDelay = 0L
        if (wait > 0L) delay(wait)

        val res = withContext(Dispatchers.IO) { runCatching { adbShell.ensureAdb() } }
        val a = res.getOrNull()
        val old = adb
        if (a == null) {
            adb = null
            runCatching { old?.close() }
            val msg = "ADB: ${res.exceptionOrNull()?.message ?: "нет связи"}"
            loading = false
            if (autoRetries < ADB_AUTO_RETRIES) {
                autoRetries++
                error = "$msg — повтор через ${ADB_RETRY_MS / 1000} с"
                reloadDelay = ADB_RETRY_MS
                reloadAt++
            } else {
                error = msg
            }
            return
        }
        autoRetries = 0
        // AdbShell может вернуть ту же живую сессию — её не закрываем.
        if (old != null && old !== a) runCatching { old.close() }
        adb = a
        val st = withContext(Dispatchers.IO) { runCatching { QuickToggles.state(a) } }
        st.onSuccess { state = it; error = null }
        st.onFailure { error = it.message ?: "не удалось прочитать состояние" }
        loading = false
    }

    LaunchedEffect(reloadAt) { load() }

    fun reload(afterMs: Long = 0L) {
        reloadDelay = afterMs
        reloadAt++
    }

    /** Одна команда с общим «занято» и перечитыванием состояния после неё. */
    fun run(label: String, afterMs: Long = 400L, block: (Adb) -> ShellResult) {
        if (busy != null) return
        val a = adb
        if (a == null) {
            error = "нет ADB"
            reload()
            return
        }
        busy = label
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { block(a) }
                    .getOrElse { ShellResult(-1, it.message ?: "прервано") }
            }
            busy = null
            error = if (r.exitCode == 0) null
            else "$label: ${r.output.trim().take(90).ifBlank { "код ${r.exitCode}" }}"
            // Соединение могло умереть (adbd/сеть) — закрываем и переподключимся при
            // следующем чтении. Затирать без close нельзя: сокет утечёт.
            if (adb === a) adb = null
            runCatching { a.close() }
            reload(afterMs)
        }
    }

    /** Приборка: запись по отпусканию, по одной; новый выбор во время записи уйдёт следом. */
    fun commitCluster(p: Int) {
        val idle = !cluster.busy
        cluster = cluster.commit(p)
        if (idle) scope.launch {
            while (true) {
                val target = cluster.writing ?: break
                val r = withContext(Dispatchers.IO) {
                    runCatching { ClusterDim.applyChecked(ctx, target) }
                        .getOrElse { BrightnessWrite(null, "Приборка: ${it.message ?: "ошибка"}") }
                }
                cluster = cluster.finished(r)
            }
        }
    }

    /** Затемнение экрана ГУ: тот же [ScreenDim], что и в «Обслуживании», 0 — выкл, максимум 90 %. */
    fun commitDim(p: Int) {
        val idle = !dim.busy
        dim = dim.commit(p)
        if (idle) scope.launch {
            while (true) {
                val target = dim.writing ?: break
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { if (target <= 0) ScreenDim.off(ctx) else ScreenDim.apply(ctx, target, persist = true) }
                        .getOrNull()
                }
                if (outcome == ScreenDim.Result.NO_PERMISSION) runCatching { ScreenDim.openPermissionScreen(ctx) }
                val r = if (outcome == null) BrightnessWrite(null, "Затемнение: ошибка")
                else BrightnessWrite(ScreenDim.load(ctx), ScreenDim.errorText(outcome))
                dim = dim.finished(r)
            }
        }
    }

    // Фактические значения: при каждом показе экрана; затемнение — ещё и из «Обслуживания»/кнопки слоя.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            cluster = cluster.read(withContext(Dispatchers.IO) { ClusterDim.read(ctx) })
            ScreenDim.flow(ctx).collect { p ->
                val v = p ?: withContext(Dispatchers.IO) { ScreenDim.load(ctx) }
                dim = dim.read(v)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            runCatching { adb?.close() }
        }
    }

    val headNote = when {
        loading -> "чтение…"
        error != null -> "ошибка"
        else -> "ADB"
    }

    val shape = RoundedCornerShape(CardScale.RADIUS_DP.dp)
    val interaction = remember { MutableInteractionSource() }
    val press = rememberPressScale(interaction)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                scaleX = press.value
                scaleY = press.value
            }
            .clip(shape)
            .background(EvoGlassGradient)
            .border(1.dp, EvoLine.copy(alpha = 0.9f), shape)
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = {},
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val sizes = CardScale.of(maxWidth.value, maxHeight.value)
            // Одна строка регуляторов (приборка и затемнение ГУ) при любой ширине. Если плиткам
            // не хватает высоты — прячем «вкл/выкл».
            val sliderH = (sizes.iconTileDp * 1.25f).coerceIn(40f, 64f)
            val brightError = listOfNotNull(cluster.error, dim.error).joinToString(" · ").ifEmpty { null }
            val shownError = brightError ?: error
            val tilesH = maxHeight.value - sizes.pad * 2f - sizes.titleSp * 1.5f -
                sizes.gap * 0.6f - (sizes.gap * 0.4f + sliderH) -
                (if (shownError != null) sizes.labelSp * 1.4f else 0f)
            val tileFullH = sizes.iconTileDp + 2f + sizes.statKeySp * 1.35f * 2f + 12f
            val tileShowState = tilesH >= tileFullH
            Column(Modifier.fillMaxSize().padding(sizes.pad.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        w.title.ifBlank { "Тумблеры" },
                        fontSize = sizes.titleSp.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = EvoFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        headNote,
                        fontSize = sizes.labelSp.sp,
                        color = if (error != null) EvoDanger else EvoMuted,
                        maxLines = 1
                    )
                }
                Spacer(Modifier.height((sizes.gap * 0.6f).dp))
                Row(
                    Modifier.fillMaxWidth().weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(sizes.gap.dp)
                ) {
                    ToggleTile(
                        label = "Wi-Fi",
                        icon = LineIcons.wifi,
                        on = state.wifi,
                        busy = busy == "Wi-Fi",
                        showState = tileShowState,
                        sizes = sizes,
                        onClick = {
                            run("Wi-Fi", 700L) { QuickToggles.setWifi(it, state.wifi != true) }
                        },
                        onLongClick = onLongClick,
                        modifier = Modifier.weight(1f)
                    )
                    ToggleTile(
                        label = "BT",
                        icon = LineIcons.bluetooth,
                        on = state.bt,
                        busy = busy == "BT",
                        showState = tileShowState,
                        sizes = sizes,
                        onClick = {
                            run("BT", 700L) { QuickToggles.setBt(it, state.bt != true) }
                        },
                        onLongClick = onLongClick,
                        modifier = Modifier.weight(1f)
                    )
                    ToggleTile(
                        label = "ADB",
                        icon = LineIcons.terminal,
                        on = state.adb,
                        busy = busy == "ADB",
                        showState = tileShowState,
                        sizes = sizes,
                        onClick = {
                            when (QuickToggles.adbTap(state.adb)) {
                                // Выключения нет: без TCP-порта EvoDeck теряет root.
                                QuickToggles.AdbTap.KEEP_ON -> adbInfo = true
                                QuickToggles.AdbTap.CONFIRM_ENABLE -> confirmAdb = true
                                QuickToggles.AdbTap.RELOAD -> {
                                    error = "ADB: состояние неизвестно, перечитываю"
                                    reload()
                                }
                            }
                        },
                        onLongClick = onLongClick,
                        modifier = Modifier.weight(1f)
                    )
                }
                // Два регулятора в одной строке: приборка и затемнение экрана ГУ.
                Spacer(Modifier.height((sizes.gap * 0.4f).dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BrightnessPill(
                        slot = cluster,
                        icon = LineIcons.gauge,
                        label = "Приборка",
                        description = "Яркость приборки",
                        sizes = sizes,
                        onDrag = { cluster = cluster.drag(it) },
                        onCancel = { cluster = cluster.cancel() },
                        onCommit = { commitCluster(it) },
                        modifier = Modifier.weight(1f).height(sliderH.dp)
                    )
                    BrightnessPill(
                        slot = dim,
                        icon = LineIcons.moon,
                        label = "Затемнение",
                        description = "Затемнение экрана ГУ",
                        sizes = sizes,
                        labelOf = ScreenDim::label,
                        onDrag = { dim = dim.drag(it) },
                        onCancel = { dim = dim.cancel() },
                        onCommit = { commitDim(it) },
                        modifier = Modifier.weight(1f).height(sliderH.dp)
                    )
                }
                shownError?.let {
                    Text(
                        it,
                        fontSize = sizes.labelSp.sp,
                        color = EvoDanger,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }

    if (adbInfo) {
        AlertDialog(
            onDismissRequest = { adbInfo = false },
            title = { Text("ADB включён") },
            text = {
                Text(
                    "${QuickToggles.ADB_KEEP_ON_TEXT}: без порта 5555 после перезапуска " +
                        "adbd или ребута не вернуть управление климатом, сиденьями, " +
                        "приборкой и ПТФ-стопом."
                )
            },
            confirmButton = {
                TextButton(onClick = { adbInfo = false }) { Text("Понятно") }
            }
        )
    }

    if (confirmAdb) {
        AlertDialog(
            onDismissRequest = { confirmAdb = false },
            title = { Text("Включить ADB?") },
            text = {
                Text(
                    "ADB по TCP (порт 5555) включится, adbd перезапустится: текущие " +
                        "сессии оборвутся. Управление вернётся через несколько секунд."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmAdb = false
                        // Повторная проверка: состояние могло обновиться, пока открыт диалог.
                        if (QuickToggles.adbTap(state.adb) == QuickToggles.AdbTap.CONFIRM_ENABLE) {
                            run("ADB", 2_500L) { QuickToggles.enableAdb(it) }
                        }
                    }
                ) { Text("Включить") }
            },
            dismissButton = {
                TextButton(onClick = { confirmAdb = false }) { Text("Отмена") }
            }
        )
    }
}

/**
 * Регулятор яркости: вся плашка — зона касания, заливка — текущий процент. Тап или движение
 * выбирают значение, отправляется оно при отпускании. Жест поглощается, поэтому клик и
 * удержание карточки (режим правки) под ним не срабатывают.
 */
@Composable
private fun BrightnessPill(
    slot: BrightnessSlot,
    icon: EvoIcon,
    label: String,
    description: String,
    sizes: CardSizes,
    labelOf: (Int) -> String = { "${it.coerceIn(0, 100)}%" },
    onDrag: (Int) -> Unit,
    onCancel: () -> Unit,
    onCommit: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val slotRef = rememberUpdatedState(slot)
    val dragRef = rememberUpdatedState(onDrag)
    val cancelRef = rememberUpdatedState(onCancel)
    val commitRef = rememberUpdatedState(onCommit)
    val shape = RoundedCornerShape(12.dp)
    val valueText = slot.shown?.let(labelOf) ?: "—"
    Row(
        modifier = modifier
            .clip(shape)
            .background(EvoFg.copy(alpha = 0.06f))
            .drawBehind {
                drawRect(EvoAccent.copy(alpha = 0.28f), size = Size(size.width * slot.fraction, size.height))
            }
            .border(
                1.dp,
                if (slot.error != null) EvoDanger else if (slot.draft != null) EvoAccent else EvoLine,
                shape
            )
            .pointerInput(Unit) {
                awaitEachGesture {
                    try {
                        // Соседний клик/удержание карточки не должен отбирать жест: свой drag важнее.
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        var target = slotRef.value.percentAt(down.position.x, size.width.toFloat())
                        dragRef.value(target)
                        var released = false
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                // Отмена жеста системой приходит как уже поглощённое отпускание.
                                target = slotRef.value.percentAt(change.position.x, size.width.toFloat())
                                released = !change.isConsumed
                                change.consume()
                                break
                            }
                            target = slotRef.value.percentAt(change.position.x, size.width.toFloat())
                            dragRef.value(target)
                            change.consume()
                        }
                        if (released) commitRef.value(target) else cancelRef.value()
                    } catch (e: CancellationException) {
                        cancelRef.value()
                        throw e
                    } catch (_: Throwable) {
                        // Сбой жеста не должен навсегда «замораживать» плашку: черновик снимаем, следующий жест работает.
                        cancelRef.value()
                    }
                }
            }
            .clearAndSetSemantics {
                contentDescription = description
                stateDescription = if (slot.shown == null) "неизвестно" else valueText
                progressBarRangeInfo = ProgressBarRangeInfo(
                    (slot.shown ?: slot.min).toFloat(), slot.min.toFloat()..slot.max.toFloat()
                )
                setProgress { v ->
                    val p = slotRef.value.fromProgress(v)
                    if (p != null) commitRef.value(p)
                    p != null
                }
            }
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (slot.busy) {
            CircularProgressIndicator(color = EvoAccent, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
        } else {
            LineIcon(icon, EvoAccent, 22.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(
                label, fontSize = 13.sp, lineHeight = 16.sp, color = EvoMuted,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                valueText, fontSize = sizes.labelSp.coerceAtLeast(16f).sp, lineHeight = 20.sp,
                fontWeight = FontWeight.SemiBold, color = EvoFg, maxLines = 1
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToggleTile(
    label: String,
    icon: EvoIcon,
    on: Boolean?,
    busy: Boolean,
    showState: Boolean,
    sizes: CardSizes,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = on == true
    val color = if (accent) EvoAccent else EvoMuted
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (accent) EvoAccent.copy(alpha = 0.14f) else EvoFg.copy(alpha = 0.04f))
            .border(
                1.dp,
                if (accent) EvoAccent.copy(alpha = 0.45f) else EvoLine.copy(alpha = 0.7f),
                RoundedCornerShape(12.dp)
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = "Режим правки"
            )
            .semantics { contentDescription = "$label: ${stateWord(on)}" }
            .padding(horizontal = 4.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        if (busy) {
            CircularProgressIndicator(
                color = EvoAccent,
                strokeWidth = 2.dp,
                modifier = Modifier.size(sizes.iconTileDp.dp)
            )
        } else {
            LineIcon(icon, color, sizes.iconTileDp.dp)
        }
        Spacer(Modifier.height(2.dp))
        Text(
            label,
            fontSize = sizes.statKeySp.sp,
            fontWeight = FontWeight.Medium,
            color = color,
            maxLines = 1
        )
        if (showState) {
            Text(
                stateWord(on),
                fontSize = sizes.statKeySp.sp,
                color = EvoMuted,
                maxLines = 1
            )
        }
    }
}

private fun stateWord(on: Boolean?): String = when (on) {
    true -> "вкл"
    false -> "выкл"
    null -> "—"
}
