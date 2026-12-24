package com.evolute.evodeck.ui.home

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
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
import com.evolute.evodeck.core.quick.BrightnessSlot
import com.evolute.evodeck.core.quick.BrightnessWrite
import com.evolute.evodeck.core.quick.HuBrightness
import com.evolute.evodeck.core.quick.QuickToggles
import com.evolute.evodeck.core.quick.ScreenBrightness
import com.evolute.evodeck.core.quick.State as QuickState
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoDanger
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoGlassGradient
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.rememberPressScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Линейные иконки в стиле LineIcons (24×24): в SpaceDecor их нет, поэтому локальные.
private val wifiIcon by lazy {
    path(
        "M3 8.8a13.5 13.5 0 0 1 18 0",
        "M6.2 12.2a9 9 0 0 1 11.6 0",
        "M9.4 15.6a4.4 4.4 0 0 1 5.2 0",
        "M12 18.8h0.01"
    )
}
private val btIcon by lazy { path("M8.5 7.5 15.5 16 12 19V5l3.5 3L8.5 16.5") }
private val adbIcon by lazy {
    path("M4 5.5h16v13H4z", "M7.5 9.5 10 12l-2.5 2.5", "M12.5 14.5h4")
}
private val sunIcon by lazy {
    path(
        "M12 8.2a3.8 3.8 0 1 0 0 7.6 3.8 3.8 0 0 0 0-7.6z",
        "M12 3.5v2M12 18.5v2M3.5 12h2M18.5 12h2",
        "M6 6l1.4 1.4M16.6 16.6 18 18M6 18l1.4-1.4M16.6 7.4 18 6"
    )
}

private fun path(vararg d: String): Path = Path().apply {
    d.forEach { addPath(PathParser().parsePathString(it).toPath()) }
}

/** Сколько раз автоматически повторить ensureAdb после ошибки (дальше — по тапу). */
private const val ADB_AUTO_RETRIES = 3
private const val ADB_RETRY_MS = 5_000L

/**
 * Виджет быстрых тумблеров: Wi-Fi, Bluetooth, ADB по TCP и яркость.
 *
 * Яркость — две плашки: слева приборка ([ClusterDim], прямой binder), справа экран ГУ
 * ([HuBrightness]: подсветка 0…100, ниже нуля — чёрный слой). Каждая со своей очередью и ошибкой
 * ([BrightnessSlot]); состояние ADB и чтение плиток их не блокируют.
 *
 * ADB поднимается сам через [AdbShell.ensureAdb] в IO; ошибки показываются текстом
 * внизу карточки и не роняют экран. Клик по плитке — переключить. ADB только
 * включается (с подтверждением: перезапуск adbd рвёт текущие сессии); выключить
 * нельзя — без TCP-порта EvoDeck теряет root ([QuickToggles.adbTap]).
 * Долгое нажатие — режим правки.
 *
 * Отдельного регулятора чёрного слоя (`core/dim`) здесь нет: он продолжает шкалу ГУ ниже нуля, −1…−10
 * (docs/EXTRA-DIM.md). Слой поверх обычной яркости — в «Обслуживание → Затемнение → Экран ГУ».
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

    // Яркость: два независимых регулятора, ADB плиток им не нужен.
    var cluster by remember { mutableStateOf(BrightnessSlot(min = ClusterDim.SLIDER_MIN_PERCENT)) }
    var screen by remember { mutableStateOf(BrightnessSlot(min = HuBrightness.MIN)) }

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

    /** Экран ГУ: так же, но своей очередью — медленный ADB не держит приборку. */
    fun commitScreen(p: Int) {
        val idle = !screen.busy
        screen = screen.commit(p)
        if (idle) scope.launch {
            while (true) {
                val target = screen.writing ?: break
                val r = withContext(Dispatchers.IO) {
                    runCatching { HuBrightness.apply(ctx, target) }
                        .getOrElse { BrightnessWrite(null, "ГУ: ${it.message ?: "ошибка"}") }
                }
                screen = screen.finished(r)
            }
        }
    }

    // Фактические значения: при каждом показе экрана; ГУ — ещё и по изменению настройки.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            cluster = cluster.read(withContext(Dispatchers.IO) { ClusterDim.read(ctx) })
            // Первое значение приходит сразу; дальше — когда слой сняли кнопкой или сменили в «Обслуживании».
            HuBrightness.changes(ctx).collect {
                screen = screen.read(withContext(Dispatchers.IO) { HuBrightness.read(ctx) })
            }
        }
    }
    DisposableEffect(Unit) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                // Чтение уходит в binder адаптера: с main-потока его не зовём.
                scope.launch {
                    screen = screen.read(withContext(Dispatchers.IO) { HuBrightness.read(ctx) })
                }
            }
        }
        runCatching { ctx.contentResolver.registerContentObserver(ScreenBrightness.uri, false, observer) }
        onDispose { runCatching { ctx.contentResolver.unregisterContentObserver(observer) } }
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
            // Одна строка яркости (приборка и ГУ) при любой ширине. Если плиткам не хватает
            // высоты — прячем «вкл/выкл».
            val sliderH = (sizes.iconTileDp * 1.25f).coerceIn(40f, 64f)
            val brightError = listOfNotNull(cluster.error, screen.error).joinToString(" · ").ifEmpty { null }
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
                        icon = wifiIcon,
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
                        icon = btIcon,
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
                        icon = adbIcon,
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
                // Яркость: слева приборка, справа экран ГУ.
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
                        slot = screen,
                        icon = sunIcon,
                        label = "ГУ",
                        description = "Яркость экрана ГУ",
                        sizes = sizes,
                        onDrag = { screen = screen.drag(it) },
                        onCancel = { screen = screen.cancel() },
                        onCommit = { commitScreen(it) },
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
    icon: Path,
    label: String,
    description: String,
    sizes: CardSizes,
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
    val valueText = slot.shown?.let(HuBrightness::label) ?: "—"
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
                    val down = awaitFirstDown()
                    down.consume()
                    var target = slotRef.value.percentAt(down.position.x, size.width.toFloat())
                    dragRef.value(target)
                    var released = false
                    while (true) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            // Отмена жеста системой приходит как уже поглощённое отпускание.
                            released = !change.isConsumed
                            change.consume()
                            break
                        }
                        target = slotRef.value.percentAt(change.position.x, size.width.toFloat())
                        dragRef.value(target)
                        change.consume()
                    }
                    if (released) commitRef.value(target) else cancelRef.value()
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
    icon: Path,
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
