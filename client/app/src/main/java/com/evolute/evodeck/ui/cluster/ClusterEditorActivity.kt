package com.evolute.evodeck.ui.cluster

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.layout.LayoutSpec
import com.evolute.evodeck.ui.diagnostics.SignalLabActivity
import com.evolute.evodeck.ui.collectAsStateWhenStarted
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.evolute.evodeck.layout.Zone
import com.evolute.evodeck.layout.ZoneValidator
import com.evolute.evodeck.profile.ProfileStore
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoAccentSoft
import com.evolute.evodeck.ui.theme.EvoBg2
import com.evolute.evodeck.ui.theme.EvoBgGradient
import com.evolute.evodeck.ui.theme.EvoCard
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoOnAccent
import com.evolute.evodeck.ui.theme.EvoRail
import com.evolute.evodeck.ui.theme.EvoTheme
import com.evolute.evodeck.ui.theme.EvoWarn
import kotlin.math.roundToInt

/**
 * Редактор приборки: превью 1280x480, виджеты можно ставить в любое место экрана
 * (в т.ч. поверх штатной карты/медиа и друг друга). Ограничения — экран, минимум 80×48,
 * 11 виджетов. Схема штатной приборки на превью — только справка. У каждого виджета
 * свой размер («Размер: N%» в панели выбранного). Раскладка у каждого профиля водителя.
 */
class ClusterEditorActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EvoTheme {
                EditorScreen()
            }
        }
    }
}

@Composable
private fun EditorScreen() {
    val ctx = LocalContext.current
    val profile = remember { ProfileStore.active(ctx) }
    // Явный id: редактор и запуск слоя (start(profile.id, …)) работают с одним профилем.
    val store = remember { ClusterLayoutStore(ctx, profile.id) }
    val items = remember { mutableStateListOf<ClusterWidget>().apply { addAll(store.load()) } }
    var overlayOn by remember { mutableStateOf(ClusterOverlayService.isRunning(ctx)) }
    var backdropOn by remember { mutableStateOf(ClusterOverlayService.isBackdropEnabled(ctx)) }
    var scale by remember { mutableStateOf(ClusterOverlayService.scale(ctx)) }
    var skinId by remember { mutableStateOf(ClusterOverlayService.skinId(ctx)) }
    var selected by remember { mutableStateOf<String?>(null) }
    var kindPicker by remember { mutableStateOf(false) }
    var addPicker by remember { mutableStateOf(false) }
    var arrangePicker by remember { mutableStateOf(false) }
    // Раскладка до «Упорядочить»/«Сброса»: вернуть можно, пока открыт редактор.
    var undo by remember { mutableStateOf<List<ClusterWidget>?>(null) }

    // Слой может остановиться сам (лимит сессии/сторож) — обновляем состояние кнопок.
    // Только пока редактор на экране; getRunningServices — binder, не в главном потоке.
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            while (true) {
                overlayOn = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    ClusterOverlayService.isRunning(ctx)
                }
                delay(1500)
            }
        }
    }

    fun check(list: List<ClusterWidget>) =
        ZoneValidator.validate(LayoutSpec.CLUSTER, list.map { it.placement() })

    fun commit(list: List<ClusterWidget>): Boolean {
        val ok = check(list).ok && store.save(list)
        if (ok) {
            items.clear()
            items.addAll(list)
        }
        return ok
    }

    Row(modifier = Modifier.fillMaxSize().background(EvoBgGradient)) {
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight()
                .padding(start = 28.dp, top = 22.dp, end = 20.dp, bottom = 20.dp)
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Место кнопкам: всё, кроме короткого заголовка и «Выход». Не поместились (узкий экран, длинная
            // тема) — прокручиваются, «Выход» остаётся на месте.
            val actionsMax = (maxWidth - 230.dp).coerceAtLeast(0.dp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                // weight(1f) — заголовок меряется после кнопок и ужимается сам: иначе длинная тема и
                // «Стоп» вытесняли за край последнюю кнопку «Выход» (на машине ряд — 1552 dp).
                Column(Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        "Приборка", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                        maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "Профиль: ${profile.name} · перетащите виджет — можно ставить в любом месте",
                        fontSize = 12.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    Modifier.widthIn(max = actionsMax).horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                EditorButton("Диагностика сигналов") {
                    ctx.startActivity(Intent(ctx, SignalLabActivity::class.java))
                }
                Spacer(Modifier.width(10.dp))
                EditorButton(if (backdropOn) "Фон: вкл" else "Фон: выкл") {
                    val next = !backdropOn
                    backdropOn = next
                    val restarted = ClusterOverlayService.setBackdropEnabled(ctx, next)
                    if (restarted) overlayOn = true
                    Toast.makeText(
                        ctx,
                        if (next) "Фон EvoDeck включён (карта и медиа остаются в прозрачных окнах)"
                        else "Фон EvoDeck выключен: видна вся штатная приборка",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                Spacer(Modifier.width(10.dp))
                // Штатный режим карты QNX (скрывает 3D-машину и разметку). Состояние QNX
                // редактор не читает, поэтому не переключатель, а явный выбор.
                EditorButton("Режим карты") {
                    android.app.AlertDialog.Builder(ctx)
                        .setTitle("Режим карты приборки")
                        .setMessage(
                            "Штатный режим QNX: «Вкл» скрывает 3D-машину и разметку, карта " +
                                "остаётся. Положение и размер самой карты задаёт приборка/навигатор — " +
                                "EvoDeck их не меняет; виджеты EvoDeck можно ставить и поверх карты."
                        )
                        .setPositiveButton("Вкл") { _, _ -> mapMode(ctx, true) }
                        .setNegativeButton("Выкл") { _, _ -> mapMode(ctx, false) }
                        .setNeutralButton("Отмена", null)
                        .show()
                }
                Spacer(Modifier.width(10.dp))
                EditorButton("Тема: ${ClusterSkin.byId(skinId).title}") {
                    val skins = ClusterSkin.ALL
                    val labels = skins.map { if (it.id == skinId) "${it.title}  ✓" else it.title }.toTypedArray()
                    val current = skins.indexOfFirst { it.id == skinId }.coerceAtLeast(0)
                    android.app.AlertDialog.Builder(ctx)
                        .setTitle("Тема приборки")
                        .setSingleChoiceItems(labels, current) { d, i ->
                            d.dismiss()
                            val skin = skins[i]
                            skinId = skin.id
                            val live = ClusterOverlayService.setSkin(ctx, skin.id)
                            if (live) overlayOn = true
                            Toast.makeText(
                                ctx,
                                if (live) "Тема приборки: ${skin.title}"
                                else "Тема приборки: ${skin.title} (применится при запуске слоя)",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
                Spacer(Modifier.width(10.dp))
                EditorButton(if (overlayOn) "Обновить приборку" else "Запустить приборку") {
                    val running = ClusterOverlayService.isRunning(ctx)
                    if (running) {
                        val applied = ClusterOverlayService.restartIfRunning(ctx)
                        Toast.makeText(
                            ctx,
                            if (applied) "Раскладка применена" else "Слой приборки не запущен",
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        store.save(items)
                        ClusterOverlayService.start(
                            ctx, profile.id, ClusterLayoutStore.encode(items), manual = true
                        )
                        overlayOn = true
                        Toast.makeText(ctx, "Запуск слоя приборки", Toast.LENGTH_SHORT).show()
                    }
                }
                if (overlayOn) {
                    Spacer(Modifier.width(10.dp))
                    EditorButton("Стоп") {
                        ClusterOverlayService.stop(ctx)
                        overlayOn = false
                        Toast.makeText(ctx, "Слой приборки остановлен", Toast.LENGTH_SHORT).show()
                    }
                }
                Spacer(Modifier.width(10.dp))
                EditorButton("Упорядочить") { arrangePicker = true }
                Spacer(Modifier.width(10.dp))
                EditorButton("Сброс") {
                    undo = items.toList()
                    commit(ClusterLayoutStore.defaults)
                    selected = null
                }
                Spacer(Modifier.width(10.dp))
                EditorButton("Добавить", primary = true) {
                    if (items.size >= LayoutSpec.CLUSTER.maxWidgets) {
                        Toast.makeText(
                            ctx,
                            "Уже ${LayoutSpec.CLUSTER.maxWidgets} из ${LayoutSpec.CLUSTER.maxWidgets}: " +
                                "удалите виджет или смените его тип (отключённые тоже занимают место)",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        addPicker = true
                    }
                }
                }
                Spacer(Modifier.width(10.dp))
                // Явный выход: правки уже сохранены (commit → store.save на каждом изменении),
                // слой приборки не трогаем — как системный «назад».
                EditorButton("Выход") {
                    (ctx as? android.app.Activity)?.finish()
                }
            }
            }
            Spacer(Modifier.height(16.dp))
            // Пропорции дисплея приборки: иначе карточки в превью растянуты.
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            ClusterCanvas(
                items = items,
                selected = selected,
                scale = scale,
                skin = ClusterSkin.byId(skinId),
                modifier = Modifier.aspectRatio(LayoutSpec.CLUSTER.width.toFloat() / LayoutSpec.CLUSTER.height),
                onSelect = { selected = it },
                onDragTo = { id, rect ->
                    val i = items.indexOfFirst { it.id == id }
                    if (i >= 0) items[i] = items[i].copy(rect = rect)
                },
                onDragEnd = { id, startRect ->
                    val current = items.firstOrNull { it.id == id }
                    if (current != null && !check(items).ok) {
                        val i = items.indexOfFirst { it.id == id }
                        if (i >= 0) items[i] = items[i].copy(rect = startRect)
                        Toast.makeText(ctx, "Не сохранено: виджет должен быть в пределах экрана", Toast.LENGTH_SHORT).show()
                    } else if (current != null) {
                        store.save(items)
                    }
                }
            )
            }
        }

        Column(
            modifier = Modifier
                .width(320.dp)
                .fillMaxHeight()
                .background(EvoRail)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                "Виджеты · ${items.size} из ${LayoutSpec.CLUSTER.maxWidgets}",
                fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = EvoFg
            )
            EditorButton("Общий размер: ${ClusterScale.percent(scale)}%") {
                val next = ClusterScale.next(scale)
                scale = next
                val restarted = ClusterOverlayService.setScale(ctx, next)
                if (restarted) overlayOn = true
                val small = items.count { it.enabled && !ClusterArrange.readable(it, next) }
                Toast.makeText(
                    ctx,
                    if (small > 0) "Общий размер: ${ClusterScale.percent(next)}%. Слишком мелких карточек: $small"
                    else "Общий размер виджетов: ${ClusterScale.percent(next)}% (свой размер — у выбранного)",
                    Toast.LENGTH_SHORT
                ).show()
            }
            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items.forEach { w ->
                    val active = w.id == selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) EvoAccentSoft else EvoCard)
                            .border(1.dp, if (active) EvoAccent else EvoLine, RoundedCornerShape(12.dp))
                            .clickable { selected = w.id }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            kindLabel(w.kind), fontSize = 14.sp,
                            color = if (w.enabled) EvoFg else EvoMuted,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            widgetFlags(w) + "${w.rect.width}×${w.rect.height}" +
                                (ClusterScale.widgetPercent(w.scale).takeIf { it != 100 }?.let { " · $it%" } ?: ""),
                            fontSize = 11.sp, color = EvoMuted, maxLines = 1
                        )
                    }
                }
                if (items.isEmpty()) {
                    Text("Пусто — нажмите «Добавить»", fontSize = 13.sp, color = EvoMuted)
                }
            }
            val sel = items.firstOrNull { it.id == selected }
            if (sel != null) {
                fun update(changed: ClusterWidget) {
                    val i = items.indexOfFirst { it.id == changed.id }
                    if (i < 0) return
                    val candidate = items.toMutableList().also { it[i] = changed }
                    if (check(candidate).ok && store.save(candidate)) {
                        items[i] = changed
                    } else {
                        Toast.makeText(ctx, "Не сохранено: проверка не прошла", Toast.LENGTH_SHORT).show()
                    }
                }
                EditorSwitch(
                    title = "Показывать",
                    hint = if (sel.enabled) "на приборке" else "скрыт, место сохранено",
                    checked = sel.enabled,
                    onChange = { update(sel.copy(enabled = it)) }
                )
                val motion = ClusterWidget.hasMotion(sel.kind)
                EditorSwitch(
                    title = "Анимация",
                    hint = when {
                        !motion -> "у этого типа нет анимации"
                        sel.animated -> "значок движется"
                        else -> "статично"
                    },
                    checked = motion && sel.animated,
                    enabled = motion,
                    onChange = { update(sel.copy(animated = it)) }
                )
                // Свой размер выбранного виджета: множитель к общему, от центра карточки.
                val pct = ClusterScale.widgetPercent(sel.scale)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    EditorButton("−") {
                        val next = sel.copy(scale = ClusterScale.stepWidget(sel.scale, -1))
                        // Уже мелкую (старая раскладка) не запрещаем — только не делаем нечитаемой новую.
                        if (ClusterArrange.readable(sel, scale) && !ClusterArrange.readable(next, scale)) {
                            Toast.makeText(ctx, "Мельче нельзя: значение не прочитать", Toast.LENGTH_SHORT).show()
                        } else update(next)
                    }
                    Text(
                        "Размер: $pct%",
                        fontSize = 14.sp, color = EvoFg,
                        modifier = Modifier.weight(1f).clickable {
                            update(sel.copy(scale = ClusterScale.WIDGET_DEFAULT))
                        },
                        maxLines = 1
                    )
                    EditorButton("+") {
                        update(sel.copy(scale = ClusterScale.stepWidget(sel.scale, +1)))
                    }
                }
                EditorButton("Сменить тип") { kindPicker = true }
                EditorButton("Удалить") {
                    val id = selected
                    if (id != null) {
                        if (commit(items.filterNot { it.id == id })) selected = null
                    }
                }
            }
            Text(
                "Можно ставить в любом месте экрана, в т.ч. поверх карты и медиа. Линии при перетаскивании — " +
                    "края, середины и равные отступы. " +
                    "Бледные блоки — схема штатной приборки. Размер выбранного: − / +, " +
                    "нажатие на «Размер» — 100%. На приборке — по кнопке «Обновить приборку».",
                fontSize = 11.sp, color = EvoMuted
            )
        }
    }

    if (addPicker) {
        KindPicker(
            title = "Добавить виджет",
            kinds = ADD_PALETTE,
            current = null,
            onDismiss = { addPicker = false },
            onPick = { kind ->
                addPicker = false
                val rect = if (kind == ClusterWidget.Kind.TACHO) ClusterLayoutStore.TACHO_RECT
                else ClusterArrange.slotFor(items, scale)
                val w = ClusterWidget(
                    "${kind.name.lowercase()}_${System.currentTimeMillis() % 100000}", kind, rect
                )
                if (commit(items + w)) {
                    selected = w.id
                } else {
                    Toast.makeText(
                        ctx,
                        "«${kindLabel(kind)}» не добавлен: раскладка не прошла проверку",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        )
    }

    if (arrangePicker) {
        val one = items.firstOrNull { it.id == selected }
        fun apply(next: List<ClusterWidget>?, fail: String, done: String) {
            arrangePicker = false
            val before = items.toList()
            val ok = next != null && commit(next)
            if (ok) undo = before
            Toast.makeText(ctx, if (ok) done else fail, Toast.LENGTH_LONG).show()
        }
        ChoiceDialog(
            title = "Упорядочить",
            text = "Карточки встают ровными рядами по бокам от машины и под картой. Штатные зоны не закрываются, " +
                "свой размер становится 100%.",
            choices = listOfNotNull(
                "Все карточки" to {
                    apply(ClusterArrange.all(items), "Не помещается: раскладка не изменена", "Готово. На приборке — «Обновить приборку»")
                },
                one?.let { w ->
                    "Только «${kindLabel(w.kind)}»" to {
                        apply(ClusterArrange.one(items, w.id, scale), "Свободного места нет: карточка осталась на месте", "Готово")
                    }
                },
                undo?.let { u ->
                    "Вернуть как было" to {
                        arrangePicker = false
                        if (commit(u)) undo = null
                    }
                }
            ),
            onDismiss = { arrangePicker = false }
        )
    }

    if (kindPicker) {
        val w = items.firstOrNull { it.id == selected }
        if (w != null) {
            KindPicker(
                title = "Тип виджета",
                kinds = ClusterWidget.Kind.values().filter { it != ClusterWidget.Kind.MEDIA },
                current = w.kind,
                onDismiss = { kindPicker = false },
                onPick = { kind ->
                    val i = items.indexOfFirst { it.id == w.id }
                    if (i >= 0) {
                        // Анимация — по умолчанию нового типа (скорость/передача — статично).
                        // Не помещается по ширине — карточка растёт: нечитаемое значение хуже сдвига края.
                        val updated = items[i].copy(
                            kind = kind, animated = ClusterWidget.defaultAnimated(kind),
                            rect = if (kind == ClusterWidget.Kind.TACHO) ClusterLayoutStore.TACHO_RECT
                            else ClusterArrange.fit(kind, items[i].rect, scale)
                        )
                        val candidate = items.toMutableList().also { it[i] = updated }
                        if (check(candidate).ok && store.save(candidate)) {
                            items[i] = updated
                        } else {
                            Toast.makeText(ctx, "Тип не сохранён: проверка не прошла", Toast.LENGTH_SHORT).show()
                        }
                    }
                    kindPicker = false
                }
            )
        } else {
            kindPicker = false
        }
    }
}

@Composable
private fun ClusterCanvas(
    items: List<ClusterWidget>,
    selected: String?,
    scale: Float = ClusterScale.DEFAULT,
    skin: ClusterSkin = ClusterSkin.DEFAULT,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
    onDragTo: (String, Zone) -> Unit,
    onDragEnd: (String, Zone) -> Unit
) {
    val spec = LayoutSpec.CLUSTER
    var startRects by remember { mutableStateOf<Map<String, Zone>>(emptyMap()) }
    var dragStartRect by remember { mutableStateOf<Zone?>(null) }
    var dragAccum by remember { mutableStateOf(Offset.Zero) }
    // Шаг сетки в координатах раскладки (1280×480).
    val gridStep = ClusterArrange.GRID
    var guides by remember { mutableStateOf<List<ClusterArrange.Guide>>(emptyList()) }
    // Значения есть, только если поток запущен (главный экран или диагностика).
    // Только пока редактор STARTED: в фоне не рекомпозируем (docs/CPU-LOAD.md).
    val vehicle by VehicleGateway.state.collectAsStateWhenStarted()
    val clock by androidx.compose.runtime.produceState("--:--") {
        while (true) {
            value = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
            delay(10_000)
        }
    }
    val data = if (vehicle.ts > 0L) clusterData(vehicle, clock) else ClusterData.SAMPLE
    // Кисти схемы штатной приборки: создаются раз, размеры подставляются на кадре.
    val schemeFill = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = 0x14FFFFFF
        }
    }
    val schemeStroke = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            color = 0x55AFC3FF.toInt()
        }
    }
    val schemeText = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99DCE6FF.toInt()
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
    }
    val dash = remember { androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(6f, 6f)) }
    val schemeRect = remember { android.graphics.RectF() }

    BoxWithConstraints(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(EvoBg2)
            .border(1.dp, EvoLine, RoundedCornerShape(18.dp))
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val kx = size.width / spec.width
            val ky = size.height / spec.height
            // Актуальная схема штатной приборки (фото 21.12.2026): карта слева, машина в
            // центре, медиа справа, индикаторы сверху, запас хода слева внизу, мощность справа.
            schemeStroke.strokeWidth = 1.5f * kx
            schemeText.textSize = 13f * ky
            fun scheme(l: Int, t: Int, r: Int, b: Int, label: String) {
                val rc = schemeRect.apply { set(l * kx, t * ky, r * kx, b * ky) }
                drawContext.canvas.nativeCanvas.drawRoundRect(rc, 10f * kx, 10f * kx, schemeFill)
                drawContext.canvas.nativeCanvas.drawRoundRect(rc, 10f * kx, 10f * kx, schemeStroke)
                drawContext.canvas.nativeCanvas.drawText(
                    label, rc.left + 8f * kx, rc.top + 18f * ky, schemeText
                )
            }
            scheme(88, 96, 358, 382, "Карта")
            scheme(520, 120, 760, 400, "Авто")
            scheme(936, 124, 1176, 356, "Медиа")
            scheme(120, 16, 1160, 84, "Индикаторы")
            scheme(100, 400, 450, 460, "Запас хода")
            scheme(700, 400, 1200, 460, "Мощность")
            // Звонок и резервные зоны штатной приборки — бледный пунктир, только справка:
            // с 1.82 виджеты можно ставить и поверх них.
            (LayoutSpec.RESERVED_OVERLAYS + LayoutSpec.STOCK_CALL).forEach { z ->
                drawRect(
                    EvoMuted.copy(alpha = 0.30f),
                    Offset(z.left * kx, z.top * ky),
                    Size(z.width * kx, z.height * ky),
                    style = Stroke(1.5f, pathEffect = dash)
                )
            }
            // Сетка для привязки: визуально 40 px, шаг перемещения 8 px.
            val grid = 40f
            val gridColor = EvoLine.copy(alpha = 0.22f)
            var gx = 0f
            while (gx <= size.width) {
                drawLine(gridColor, Offset(gx, 0f), Offset(gx, size.height), 1f)
                gx += grid * kx
            }
            var gy = 0f
            while (gy <= size.height) {
                drawLine(gridColor, Offset(0f, gy), Offset(size.width, gy), 1f)
                gy += grid * ky
            }
        }

        val density = LocalDensity.current
        val canvasWpx = with(density) { maxWidth.toPx() }
        val canvasHpx = with(density) { maxHeight.toPx() }

        items.forEach { w ->
            val sr = ClusterScale.effective(w.rect, scale, w.scale)
            val fx = sr.left / spec.width.toFloat()
            val fy = sr.top / spec.height.toFloat()
            val fw = sr.width / spec.width.toFloat()
            val fh = sr.height / spec.height.toFloat()
            Box(
                modifier = Modifier
                    .offset(x = maxWidth * fx, y = maxHeight * fy)
                    .size(width = maxWidth * fw, height = maxHeight * fh)
                    // Отключённый виджет: полупрозрачный, но его место видно и он перетаскивается.
                    .alpha(if (w.enabled) 1f else 0.35f)
                    // Рамка выбора — снаружи: сама карточка выглядит ровно как на приборке.
                    .then(
                        if (w.id == selected) Modifier.border(2.dp, EvoAccent, RoundedCornerShape(12.dp)) else Modifier
                    )
                    .pointerInput(w.id, canvasWpx, canvasHpx, scale) {
                        detectDragGestures(
                            onDragStart = {
                                onSelect(w.id)
                                val actual = items.firstOrNull { it.id == w.id }?.rect ?: w.rect
                                startRects = startRects + (w.id to actual)
                                dragStartRect = actual
                                dragAccum = Offset.Zero
                            },
                            onDrag = { change, delta ->
                                change.consume()
                                val base = dragStartRect ?: w.rect
                                dragAccum += delta
                                val kx = spec.width / canvasWpx
                                val ky = spec.height / canvasHpx
                                val rawLeft = base.left + dragAccum.x * kx
                                val rawTop = base.top + dragAccum.y * ky
                                val nx = ((rawLeft / gridStep).roundToInt() * gridStep)
                                    .coerceIn(0, spec.width - base.width)
                                val ny = ((rawTop / gridStep).roundToInt() * gridStep)
                                    .coerceIn(0, spec.height - base.height)
                                // Равняем то, что видно: окно с учётом размера, а не базовый прямоугольник.
                                fun seen(r: Zone, s: Float) = ClusterScale.effective(r, scale, s)
                                val own = items.firstOrNull { it.id == w.id }?.scale ?: w.scale
                                val free = Zone(rawLeft.roundToInt(), rawTop.roundToInt(), rawLeft.roundToInt() + base.width, rawTop.roundToInt() + base.height)
                                val snap = ClusterArrange.snap(
                                    seen(free, own),
                                    items.filter { it.id != w.id && it.enabled }.map { seen(it.rect, it.scale) }
                                )
                                val sx = snap.guides.any { it.vertical }
                                val sy = snap.guides.any { !it.vertical }
                                val l = (if (sx) free.left + snap.dx else nx).coerceIn(0, spec.width - base.width)
                                val t = (if (sy) free.top + snap.dy else ny).coerceIn(0, spec.height - base.height)
                                guides = snap.guides
                                onDragTo(w.id, Zone(l, t, l + base.width, t + base.height))
                            },
                            onDragEnd = {
                                val fallback = items.firstOrNull { it.id == w.id }?.rect ?: w.rect
                                onDragEnd(w.id, dragStartRect ?: startRects[w.id] ?: fallback)
                                dragStartRect = null
                                guides = emptyList()
                                dragAccum = Offset.Zero
                            },
                            onDragCancel = {
                                val start = dragStartRect ?: startRects[w.id]
                                if (start != null) onDragTo(w.id, start)
                                dragStartRect = null
                                guides = emptyList()
                                dragAccum = Offset.Zero
                            }
                        )
                    }
            ) {
                ClusterCard(
                    ClusterCardContent.of(w.kind, data), sr.width, sr.height,
                    animated = w.animated && w.enabled, modifier = Modifier.fillMaxSize(), skin = skin
                )
            }
        }
        // Направляющие поверх карточек — только пока тянут.
        if (guides.isNotEmpty()) Canvas(Modifier.fillMaxSize()) {
            guides.forEach { g ->
                val color = if (g.gap) EvoWarn else EvoAccent
                val effect = if (g.gap) dash else null
                if (g.vertical) {
                    val x = g.at * size.width / spec.width
                    drawLine(color, Offset(x, 0f), Offset(x, size.height), 2f, pathEffect = effect)
                } else {
                    val y = g.at * size.height / spec.height
                    drawLine(color, Offset(0f, y), Offset(size.width, y), 2f, pathEffect = effect)
                }
            }
        }
        if (vehicle.ts <= 0L) Text(
            "Нет данных машины — в карточках примеры",
            fontSize = 12.sp, color = EvoMuted,
            modifier = Modifier.align(Alignment.BottomCenter).padding(6.dp)
        )
    }
}

/** Порядок в «Добавить»: сначала скорость и передача, затем остальные. */
private val ADD_PALETTE = listOf(
    ClusterWidget.Kind.SPEED, ClusterWidget.Kind.GEAR,
    ClusterWidget.Kind.FUEL, ClusterWidget.Kind.RANGE,
    ClusterWidget.Kind.CLOCK, ClusterWidget.Kind.POWER,
    ClusterWidget.Kind.BATTERY, ClusterWidget.Kind.TEMP,
    ClusterWidget.Kind.VOLTAGE, ClusterWidget.Kind.CLIMATE,
    ClusterWidget.Kind.BRAKE, ClusterWidget.Kind.DOORS,
    ClusterWidget.Kind.RPM, ClusterWidget.Kind.TACHO, ClusterWidget.Kind.COOLANT,
    ClusterWidget.Kind.ENERGY, ClusterWidget.Kind.CAMERA
)

/** Сетка 2 колонки с прокруткой: все типы видны явно, диалог помещается на ГУ 720 px. */
@Composable
private fun KindPicker(
    title: String,
    kinds: List<ClusterWidget.Kind>,
    current: ClusterWidget.Kind?,
    onDismiss: () -> Unit,
    onPick: (ClusterWidget.Kind) -> Unit
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = EvoCard,
        title = { Text(title, color = EvoFg, fontSize = 20.sp) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                kinds.chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        pair.forEach { kind ->
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (kind == current) EvoAccentSoft else EvoCard2)
                                    .clickable { onPick(kind) }
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(kindLabel(kind), fontSize = 15.sp, color = EvoFg, maxLines = 1)
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text("Закрыть", color = EvoMuted)
            }
        }
    )
}

/** Выбор действия крупными строками. */
@Composable
private fun ChoiceDialog(title: String, text: String, choices: List<Pair<String, () -> Unit>>, onDismiss: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = EvoCard,
        title = { Text(title, color = EvoFg, fontSize = 20.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(text, fontSize = 14.sp, color = EvoMuted)
                choices.forEach { (label, action) ->
                    Box(
                        Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(12.dp))
                            .background(EvoCard2).clickable { action() }.padding(horizontal = 16.dp),
                        contentAlignment = Alignment.CenterStart
                    ) { Text(label, fontSize = 16.sp, color = EvoFg, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Закрыть", color = EvoMuted) }
        }
    )
}

@Composable
private fun EditorButton(text: String, primary: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(46.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (primary) EvoAccent else EvoCard)
            .border(1.dp, if (primary) Color.Transparent else EvoLine, RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            color = if (primary) EvoOnAccent else EvoFg
        )
    }
}

/**
 * Строка «название + подсказка + переключатель» в стиле EvoTheme: включён — дорожка
 * EvoAccent @ 45 %, бегунок EvoFg; выключен — EvoLine и EvoMuted; недоступен — приглушён.
 */
@Composable
private fun EditorSwitch(
    title: String,
    hint: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(EvoCard)
            .border(1.dp, EvoLine, RoundedCornerShape(12.dp))
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp, color = if (enabled) EvoFg else EvoMuted, maxLines = 1)
            Text(hint, fontSize = 11.sp, color = EvoMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        androidx.compose.material3.Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = androidx.compose.material3.SwitchDefaults.colors(
                checkedThumbColor = EvoFg,
                checkedTrackColor = EvoAccent.copy(alpha = 0.45f),
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = EvoMuted,
                uncheckedTrackColor = EvoLine,
                uncheckedBorderColor = Color.Transparent,
                disabledUncheckedThumbColor = EvoMuted.copy(alpha = 0.4f),
                disabledUncheckedTrackColor = EvoLine.copy(alpha = 0.5f),
                disabledUncheckedBorderColor = Color.Transparent
            )
        )
    }
}

private fun kindLabel(kind: ClusterWidget.Kind): String = ClusterCardText.title(kind)

/** Пометки строки списка: скрыт / анимация. */
private fun widgetFlags(w: ClusterWidget): String = buildString {
    if (!w.enabled) append("скрыт · ")
    if (w.enabled && w.animated && ClusterWidget.hasMotion(w.kind)) append("◌ · ")
}

/** Штатный режим карты QNX ([com.evolute.evodeck.core.cluster.ClusterMode]); итог — тостом. */
private fun mapMode(ctx: android.content.Context, map: Boolean) {
    com.evolute.evodeck.core.cluster.ClusterMode.setMapMode(ctx, map) { ok ->
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(
                ctx,
                when {
                    !ok -> "Приборка не переключила режим карты: занята или не ответила"
                    map -> "Режим карты: 3D-машина скрыта"
                    else -> "Обычный режим приборки"
                },
                Toast.LENGTH_SHORT
            ).show()
        }
    }
}
