package com.evolute.evodeck.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import com.evolute.evodeck.core.climate.Airflow
import com.evolute.evodeck.core.climate.ClimateCardDims
import com.evolute.evodeck.core.climate.ClimateLimits
import com.evolute.evodeck.core.climate.ClimateMath
import com.evolute.evodeck.ui.theme.EvoAccent
import com.evolute.evodeck.ui.theme.EvoCard2
import com.evolute.evodeck.ui.theme.EvoFg
import com.evolute.evodeck.ui.theme.EvoLine
import com.evolute.evodeck.ui.theme.EvoMuted
import com.evolute.evodeck.ui.theme.EvoWarn

private val FIELD_TOUCH = ClimateCardDims.MIN_TOUCH_DP.dp
private val OPTION_GAP = 10.dp

/** Черновик пресета. null — «не менять этот параметр». */
internal data class ClimatePresetDraft(
    val name: String = "",
    val tempC: Double? = null,
    val fan: Int? = null,
    val airflow: Airflow? = null,
    val ac: Boolean? = null,
    val auto: Boolean? = null,
    val defrost: Boolean? = null
) {
    /** Есть ли хоть один параметр, кроме имени. */
    fun hasParams(): Boolean =
        tempC != null || fan != null || airflow != null || ac != null || auto != null || defrost != null

    /** Короткая подпись для чипа на карточке. */
    fun summary(): String = buildList {
        tempC?.let { add("${ClimateMath.label(it)}°") }
        fan?.let { add("вент $it") }
        airflow?.let { add(it.label) }
        ac?.let { add(if (it) "A/C" else "без A/C") }
        auto?.let { if (it) add("AUTO") }
        defrost?.let { if (it) add("стекло") }
    }.joinToString(" · ").ifBlank { "без изменений" }
}

/** Открытый редактор: [id] == null — создание нового пресета. */
internal data class ClimatePresetEditor(val id: String?, val draft: ClimatePresetDraft)

/**
 * Новый пресет климата: имя и набор параметров. Пустой параметр («Не менять»)
 * в команду не попадает. Ошибки — строкой в окне, без тостов.
 */
@Composable
internal fun ClimatePresetDialog(
    draft: ClimatePresetDraft,
    editing: Boolean,
    onSave: (ClimatePresetDraft) -> String?,
    onDelete: (() -> String?)?,
    onDismiss: () -> Unit
) {
    var d by remember(draft) { mutableStateOf(draft) }
    var error by remember(draft) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(draft) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
        modifier = Modifier.widthIn(max = 860.dp).padding(24.dp),
        title = {
            Text(
                if (editing) "Изменить пресет" else "Новый пресет климата",
                color = EvoFg, fontSize = 28.sp, fontWeight = FontWeight.SemiBold
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "Пресет отправит только выбранные параметры — по очереди, после " +
                        "подтверждения канала. «Не менять» оставляет параметр как есть.",
                    fontSize = 18.sp, color = EvoMuted
                )
                Spacer(Modifier.height(12.dp))

                FieldLabel("Название")
                Spacer(Modifier.height(6.dp))
                BasicTextField(
                    value = d.name,
                    onValueChange = { d = d.copy(name = it.take(32)) },
                    singleLine = true,
                    cursorBrush = SolidColor(EvoAccent),
                    textStyle = TextStyle(color = EvoFg, fontSize = 26.sp, fontWeight = FontWeight.SemiBold),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (d.name.isEmpty()) {
                                Text("Например, «Утро»", color = EvoMuted, fontSize = 26.sp)
                            }
                            inner()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = FIELD_TOUCH)
                        .clip(RoundedCornerShape(14.dp))
                        .background(EvoCard2)
                        .border(1.dp, EvoLine, RoundedCornerShape(14.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                )

                Spacer(Modifier.height(14.dp))
                FieldLabel("Температура, °C")
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OptionChip(
                        selected = d.tempC == null,
                        text = "Не менять",
                        width = 150.dp,
                        onClick = { d = d.copy(tempC = null) }
                    )
                    Spacer(Modifier.width(OPTION_GAP))
                    StepperButton(
                        text = "−",
                        enabled = d.tempC != null,
                        onClick = {
                            d = d.copy(tempC = ClimateMath.step(d.tempC, -1))
                        }
                    )
                    Text(
                        d.tempC?.let { ClimateMath.label(it) } ?: "—",
                        fontSize = 30.sp, fontWeight = FontWeight.SemiBold, color = EvoFg,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.width(96.dp)
                    )
                    StepperButton(
                        text = "+",
                        enabled = d.tempC == null || ClimateMath.canStep(d.tempC, +1),
                        onClick = {
                            d = d.copy(tempC = ClimateMath.step(d.tempC ?: (ClimateLimits.TEMP_MIN + 5.0), +1))
                        }
                    )
                }

                Spacer(Modifier.height(14.dp))
                FieldLabel("Вентилятор")
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OptionChip(
                        selected = d.fan == null,
                        text = "Не менять",
                        width = 150.dp,
                        onClick = { d = d.copy(fan = null) }
                    )
                    Spacer(Modifier.width(OPTION_GAP))
                }
                Spacer(Modifier.height(6.dp))
                (ClimateLimits.FAN_MIN..ClimateLimits.FAN_MAX).chunked(5).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(OPTION_GAP)) {
                        row.forEach { level ->
                            OptionChip(
                                selected = d.fan == level,
                                text = "$level",
                                onClick = { d = d.copy(fan = level) }
                            )
                        }
                    }
                    Spacer(Modifier.height(OPTION_GAP))
                }

                Spacer(Modifier.height(4.dp))
                FieldLabel("Обдув")
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(OPTION_GAP)) {
                    OptionChip(
                        selected = d.airflow == null,
                        text = "Не менять",
                        width = 150.dp,
                        onClick = { d = d.copy(airflow = null) }
                    )
                    Airflow.CYCLE.take(2).forEach { a ->
                        OptionChip(
                            selected = d.airflow == a,
                            text = a.label,
                            width = 170.dp,
                            onClick = { d = d.copy(airflow = a) }
                        )
                    }
                }
                Spacer(Modifier.height(OPTION_GAP))
                Row(horizontalArrangement = Arrangement.spacedBy(OPTION_GAP)) {
                    Airflow.CYCLE.drop(2).forEach { a ->
                        OptionChip(
                            selected = d.airflow == a,
                            text = a.label,
                            width = 170.dp,
                            onClick = { d = d.copy(airflow = a) }
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                ToggleRow("A/C", d.ac) { d = d.copy(ac = it) }
                Spacer(Modifier.height(8.dp))
                // AUTO у F515 — только включение (штатная клавиша), «выкл» не предлагаем.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("AUTO", fontSize = 22.sp, color = EvoFg, modifier = Modifier.width(190.dp))
                    OptionChip(selected = d.auto == null, text = "Не менять", width = 150.dp) { d = d.copy(auto = null) }
                    Spacer(Modifier.width(OPTION_GAP))
                    OptionChip(selected = d.auto == true, text = "Включить", width = 130.dp) { d = d.copy(auto = true) }
                }
                Spacer(Modifier.height(8.dp))
                ToggleRow("Обдув стекла", d.defrost) { d = d.copy(defrost = it) }

                if (error != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(error!!, fontSize = 20.sp, color = EvoWarn, fontWeight = FontWeight.SemiBold)
                }
                if (confirmDelete) {
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "Удалить пресет «${d.name.ifBlank { "без названия" }}» безвозвратно?",
                        fontSize = 20.sp, color = EvoWarn
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(OPTION_GAP)) {
                        TextButton(
                            modifier = Modifier.heightIn(min = FIELD_TOUCH),
                            onClick = {
                                val e = onDelete?.invoke()
                                if (e != null) {
                                    error = e
                                    confirmDelete = false
                                } else {
                                    onDismiss()
                                }
                            }
                        ) { Text("Удалить", color = EvoWarn, fontSize = 22.sp) }
                        TextButton(
                            modifier = Modifier.heightIn(min = FIELD_TOUCH),
                            onClick = { confirmDelete = false }
                        ) { Text("Оставить", color = EvoMuted, fontSize = 22.sp) }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.heightIn(min = FIELD_TOUCH),
                onClick = {
                    val trimmed = d.copy(name = d.name.trim())
                    val err = when {
                        trimmed.name.isEmpty() -> "Введите название пресета"
                        !trimmed.hasParams() -> "Выберите хотя бы один параметр"
                        else -> onSave(trimmed)
                    }
                    if (err != null) {
                        error = err
                    } else {
                        onDismiss()
                    }
                }
            ) { Text("Сохранить", color = EvoAccent, fontSize = 22.sp) }
        },
        dismissButton = {
            Row {
                if (editing && onDelete != null && !confirmDelete) {
                    TextButton(
                        modifier = Modifier.heightIn(min = FIELD_TOUCH),
                        onClick = { confirmDelete = true }
                    ) { Text("Удалить", color = EvoWarn, fontSize = 20.sp) }
                }
                TextButton(
                    modifier = Modifier.heightIn(min = FIELD_TOUCH),
                    onClick = onDismiss
                ) { Text("Отмена", color = EvoMuted, fontSize = 20.sp) }
            }
        }
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, fontSize = 20.sp, color = EvoMuted)
}

/** Крупная опция-переключатель (не меньше 64 dp по высоте, ширина по умолчанию 88 dp). */
@Composable
private fun OptionChip(
    selected: Boolean,
    text: String,
    width: Dp = 88.dp,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = Modifier
            .size(width = width, height = 64.dp)
            .clip(shape)
            .background(if (selected) EvoAccent.copy(alpha = 0.22f) else EvoFg.copy(alpha = 0.07f))
            .border(1.dp, if (selected) EvoAccent.copy(alpha = 0.55f) else EvoLine, shape)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 20.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) EvoAccent else EvoFg,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp)
        )
    }
}

@Composable
private fun StepperButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(EvoFg.copy(alpha = if (enabled) 0.08f else 0.03f))
            .border(1.dp, EvoLine, RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text, fontSize = 34.sp, fontWeight = FontWeight.Medium,
            color = if (enabled) EvoFg else EvoMuted
        )
    }
}

@Composable
private fun ToggleRow(label: String, value: Boolean?, onSet: (Boolean?) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 22.sp, color = EvoFg, modifier = Modifier.width(190.dp))
        OptionChip(selected = value == null, text = "Не менять", width = 150.dp) { onSet(null) }
        Spacer(Modifier.width(OPTION_GAP))
        OptionChip(selected = value == true, text = "Вкл", width = 100.dp) { onSet(true) }
        Spacer(Modifier.width(OPTION_GAP))
        OptionChip(selected = value == false, text = "Выкл", width = 100.dp) { onSet(false) }
    }
}

// ---------------------------------------------------------------- чипы на карточке

/** Один чип-пресет на карточке. */
internal data class ClimatePresetChip(
    val label: String,
    val value: String? = null,
    val active: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
    val onLongClick: (() -> Unit)? = null
)

/**
 * Полоса пресетов на карточке: горизонтальная прокрутка, крупные цели,
 * «＋» в конце. Пока есть [notice], он показывается вместо чипов — ошибки
 * видны и на широкой раскладке, где нижней строки нет.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ClimatePresetStrip(
    chips: List<ClimatePresetChip>,
    height: Float,
    notice: String?,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
    addLabel: String = "Новый пресет"
) {
    val h = height.coerceAtLeast(PRESET_STRIP_MIN_DP)
    val titleSp = (h * 0.34f).coerceIn(14f, 21f)
    val valueSp = (h * 0.25f).coerceIn(11f, 16f)
    Row(
        modifier
            .fillMaxWidth()
            .height(h.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (notice != null) {
            Box(
                Modifier
                    .heightIn(min = h.dp)
                    .widthIn(max = 760.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(EvoWarn.copy(alpha = 0.14f))
                    .border(1.dp, EvoWarn.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 4.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    notice, fontSize = titleSp.sp, color = EvoWarn,
                    maxLines = 2, overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            chips.forEach { chip -> Chip(chip, h, titleSp, valueSp) }
            Box(
                Modifier
                    .height(h.dp)
                    .widthIn(min = 96.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(EvoAccent.copy(alpha = 0.12f))
                    .border(1.dp, EvoAccent.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                    .combinedClickable(
                        role = Role.Button,
                        onClickLabel = addLabel,
                        onClick = onAdd,
                        onLongClick = onAdd
                    )
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "＋ $addLabel", fontSize = titleSp.sp, color = EvoAccent,
                    fontWeight = FontWeight.SemiBold, maxLines = 1
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Chip(
    chip: ClimatePresetChip,
    height: Float,
    titleSp: Float,
    valueSp: Float
) {
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        chip.active && chip.enabled -> EvoAccent.copy(alpha = 0.22f)
        chip.active -> EvoAccent.copy(alpha = 0.10f)
        chip.enabled -> EvoFg.copy(alpha = 0.07f)
        else -> EvoFg.copy(alpha = 0.03f)
    }
    val fg = when {
        !chip.enabled -> EvoMuted
        chip.active -> EvoAccent
        else -> EvoFg
    }
    Box(
        Modifier
            .height(height.dp)
            .widthIn(min = 104.dp, max = 300.dp)
            .clip(shape)
            .background(bg)
            .border(
                1.dp,
                if (chip.active) EvoAccent.copy(alpha = 0.45f) else EvoLine,
                shape
            )
            .combinedClickable(
                role = Role.Button,
                onClickLabel = chip.label,
                onClick = chip.onClick,
                onLongClick = chip.onLongClick
            )
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Column {
            Text(
                chip.label, fontSize = titleSp.sp, color = fg,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (!chip.value.isNullOrBlank()) {
                Text(
                    chip.value, fontSize = valueSp.sp, color = if (chip.enabled) EvoMuted else EvoMuted.copy(alpha = 0.7f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Минимальная высота полосы пресетов на карточке, dp: цель не меньше [ClimateCardDims.MIN_TOUCH_DP]. */
internal const val PRESET_STRIP_MIN_DP = ClimateCardDims.MIN_TOUCH_DP

/** Высота полосы пресетов для карточки высотой [heightDp] (dp). */
internal fun presetStripHeight(heightDp: Float): Float =
    (heightDp * 0.24f).coerceIn(PRESET_STRIP_MIN_DP, 104f)
