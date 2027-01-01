package com.evolute.evodeck.ui.cluster

import com.evolute.evodeck.core.DoorState
import com.evolute.evodeck.core.EngineRpmCard
import com.evolute.evodeck.core.EngineSignals
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.ui.cluster.ClusterWidget.Kind
import java.util.Locale

/**
 * Единый каркас карточек приборки: размеры, тексты и содержимое. Чистая логика без Android.
 * Все величины — пиксели дисплея 1280×480 (не dp/sp), поэтому живой слой и превью редактора считают одно и то
 * же, а превью только масштабирует готовую картинку. Описание — docs/CLUSTER-EDITOR.md, «Стиль карточек».
 */
object ClusterCardStyle {
    const val RADIUS = 14f
    const val BORDER = 1f
    /** Акцентная метка слева от подписи — там, где значку нет места. */
    const val TICK_W = 3f
    const val TICK_GAP = 6f
    const val ART_GAP = 10f
    /** Значок в строке подписи: зазор до текста, доля высоты карточки, предел и просвет до цифр. */
    const val HEAD_GAP = 6f
    private const val HEAD_K = 0.32f
    const val HEAD_MAX = 28f
    const val HEAD_CLEAR = 4f
    /** Большой значок слева мельче этого не делается: тогда он уходит в строку подписи. */
    private const val ART_MIN = 44f
    /** Доля кегля, которую число сохраняет рядом с большим значком. */
    private const val ART_VALUE_K = 0.72f
    /** Подписи нужно столько кеглей ширины («Заряд»), иначе она мельчает — тогда меньше значок. */
    private const val LABEL_EMS = 4.2f
    private const val HEAD_MIN = 14f
    const val ART_MAX = 64f
    const val BAR_H = 4f
    const val VALUE_MAX = 44f
    /** Кегль единицы относительно числа. */
    const val UNIT_K = 0.46f
    const val UNIT_GAP_K = 0.14f
    /** Главное значение мельче этого на приборке не прочитать. */
    const val READABLE_VALUE = 16f
    const val READABLE_H = 44
    /** Ниже значок тормоза уже не читается. */
    private const val FEATURE_ART_MIN = 24f
    /** Высота цифр и заглавных букв, доля кегля. */
    private const val CAP = 0.71f

    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        val width: Float get() = right - left
        val height: Float get() = bottom - top
    }

    /**
     * Разметка карточки. Нулевой кегль — строки нет. [subInline] — вторая строка справа от значения (длинная
     * низкая карточка). [centered] — значок сверху, строка под ним по центру (узкие «Тормоз» и «Двери»).
     * [header] — значок в строке подписи: карточка мала для большого, значение своего размера не теряет.
     */
    data class Layout(
        val padH: Float, val padV: Float,
        val art: Box?,
        val textLeft: Float, val textRight: Float,
        val labelSize: Float, val labelBaseline: Float,
        val valueSize: Float, val valueTop: Float, val valueBottom: Float, val valueBaseline: Float,
        val subSize: Float, val subBaseline: Float, val subInline: Boolean,
        val bar: Box?,
        val centered: Boolean = false,
        val header: Boolean = false,
        val labelLeft: Float = textLeft,
        /** Состояние автостопов/ПТФ: у узкого «Тормоза» над значком, у широкого вместо названия. 0 — своей строки нет. */
        val featureSize: Float = 0f,
        val featureBaseline: Float = 0f
    ) {
        val textWidth: Float get() = textRight - textLeft
    }

    private fun isPicture(kind: Kind) = kind == Kind.BRAKE || kind == Kind.DOORS

    /** Ширина значка к его высоте: тормоз — квадрат; машина сверху с местом под открытые двери 0,78. */
    fun artRatio(kind: Kind): Float = when (kind) {
        Kind.DOORS -> 0.78f
        else -> 1f
    }

    fun layout(d: ClusterCardContent, w: Float, h: Float): Layout = layout(d.kind, w, h, d.sub != null, d.feature.isNotEmpty())

    fun layout(kind: Kind, w: Float, h: Float, hasSub: Boolean = false, hasFeature: Boolean = false): Layout {
        val padH = if (w < 110f) 8f else 12f
        val padV = (h * 0.10f).coerceIn(5f, 10f)
        val cw = w - 2 * padH
        val ch = h - 2 * padV

        if (isPicture(kind) && w < h * 2.2f && ch >= 40f) {
            val size = (h * 0.19f).coerceIn(12f, 18f)
            val zone = size * 1.25f
            val fs = (h * 0.13f).coerceIn(9.5f, 12f)
            // Строка состояния — только если значок остаётся узнаваемым.
            val strip = if (hasFeature && ch - zone - 3f - fs * 1.25f >= FEATURE_ART_MIN) fs * 1.25f else 0f
            val room = ch - zone - 3f - strip
            val artH = minOf(room, cw / artRatio(kind))
            val artW = artH * artRatio(kind)
            val top = h - padV - zone
            val artTop = padV + strip + (room - artH) / 2f
            return Layout(
                padH, padV, Box((w - artW) / 2f, artTop, (w + artW) / 2f, artTop + artH),
                padH, w - padH, 0f, 0f, size, top, h - padV, baseline(top, h - padV, size),
                0f, 0f, false, null, centered = true,
                featureSize = if (strip > 0f) fs else 0f, featureBaseline = if (strip > 0f) padV + fs * 0.95f else 0f
            )
        }

        val ratio = artRatio(kind)
        val art: Box? = when {
            isPicture(kind) -> minOf(ch, ART_MAX, cw * 0.42f / ratio).takeIf { cw - it * ratio - ART_GAP >= 40f }
            // Большой значок слева — только если число почти не уменьшится.
            ClusterGlyph.has(kind) -> minOf(
                ch, ART_MAX, cw - ART_GAP - ClusterCardText.width(ClusterCardText.sample(kind), minOf(h * 0.5f, VALUE_MAX) * ART_VALUE_K)
            ).takeIf { it >= ART_MIN }
            else -> null
        }?.let { artH -> Box(padH, (h - artH) / 2f, padH + artH * ratio, (h + artH) / 2f) }
        val left = if (art == null) padH else art.right + ART_GAP
        val right = w - padH

        // Подпись «Тормоз»/«Двери» — только если хватает высоты: значок понятен и без неё.
        val header = !isPicture(kind) || ch >= 60f
        val labelSize = if (header) (h * 0.16f).coerceIn(10f, 14f) else 0f
        val labelH = labelSize * 1.2f
        val wantSub = hasSub && (isPicture(kind) || kind == Kind.RANGE)
        val subSize = (h * 0.15f).coerceIn(10f, 13f)
        val subH = subSize * 1.3f
        // В самой низкой карточке полоса отняла бы место у процента.
        val withBar = kind == Kind.FUEL && ch >= 36f
        val barH = if (withBar) BAR_H + 3f else 0f
        val free = ch - labelH - barH
        // Вторая строка не отбирает место у значения: не помещается — уходит вправо или не рисуется.
        val below = wantSub && (isPicture(kind) || cw >= 130f) && free - subH >= READABLE_VALUE
        val inline = wantSub && !below && cw >= 200f
        val top = padV + labelH
        val bottom = h - padV - barH - if (below) subH else 0f
        val size = minOf((bottom - top) * 0.88f, h * 0.5f, VALUE_MAX)
        if (art == null && ClusterGlyph.has(kind)) {
            // Цифры ниже своего кегля почти на треть: свободная высота отдаётся значку.
            val icon = minOf(bottom - padV - size * CAP - HEAD_CLEAR, h * HEAD_K, HEAD_MAX, cw - HEAD_GAP - labelSize * LABEL_EMS)
            if (icon >= maxOf(HEAD_MIN, labelH)) {
                val mid = padV + icon / 2f
                val digits = padV + icon + 1f
                return Layout(
                    padH, padV, Box(padH, padV, padH + icon, padV + icon), padH, right,
                    labelSize, mid + labelSize * CAP / 2f,
                    size, digits, bottom, baseline(digits, bottom, size),
                    if (below || inline) subSize else 0f,
                    if (inline) baseline(digits, bottom, size) else h - padV - subSize * 0.25f,
                    inline, if (withBar) Box(padH, h - padV - BAR_H, right, h - padV) else null,
                    header = true, labelLeft = padH + icon + HEAD_GAP
                )
            }
        }
        val bar = if (withBar) Box(left, h - padV - BAR_H, right, h - padV) else null
        return Layout(
            padH, padV, art, left, right,
            labelSize, padV + labelSize * 0.95f,
            size, top, bottom, baseline(top, bottom, size),
            if (below || inline) subSize else 0f,
            if (inline) baseline(top, bottom, size) else h - padV - subSize * 0.25f,
            inline, bar,
            featureSize = if (hasFeature) labelSize else 0f, featureBaseline = if (hasFeature) padV + labelSize * 0.95f else 0f
        )
    }

    /** Цифры — по центру строки. */
    private fun baseline(top: Float, bottom: Float, size: Float) = (top + bottom) / 2f + size * CAP / 2f

    /** Самый маленький размер окна, при котором значение ещё читается. */
    fun minWidth(kind: Kind): Int = when {
        isPicture(kind) -> 80
        else -> maxOf(64, kotlin.math.ceil(ClusterCardText.width(ClusterCardText.sample(kind), READABLE_VALUE) + 16f).toInt())
    }

    fun readable(kind: Kind, w: Int, h: Int): Boolean = w >= minWidth(kind) && h >= READABLE_H
}

/** Тексты карточек — одни для слоя, редактора и предпросмотра. */
object ClusterCardText {
    const val NONE = "—"

    /** Число и единица; [unit] пустая — единицы нет. */
    data class Value(val main: String, val unit: String)

    private val NUMBER = Regex("^([≈−-]?\\d+(?:[.,]\\d+)?)\\s*(%|°C|°|кВт|км/ч|км|В|м)$")

    fun split(raw: String): Value =
        NUMBER.matchEntire(raw)?.let { Value(it.groupValues[1], it.groupValues[2]) } ?: Value(raw, "")

    /** Подписи от полной к короткой: берётся первая, что влезает целиком. */
    fun labels(kind: Kind): List<String> = when (kind) {
        Kind.CLOCK -> listOf("Время")
        Kind.SPEED -> listOf("Скорость", "км/ч")
        Kind.POWER -> listOf("Мощность", "Мощн.")
        Kind.BATTERY -> listOf("Заряд")
        Kind.TEMP -> listOf("Температура в салоне", "В салоне", "Салон")
        Kind.VOLTAGE -> listOf("Напряжение", "Напр.")
        Kind.CLIMATE -> listOf("Климат")
        Kind.RANGE -> listOf("Запас хода", "Запас")
        Kind.CONSUMPTION -> listOf("Расход")
        Kind.BRAKE -> listOf("Тормоз")
        Kind.TACHO -> listOf("Тахометр")
        Kind.RPM -> listOf("Обороты ДВС", "ДВС")
        Kind.COOLANT -> listOf("Температура ОЖ", "Темп. ОЖ", "ОЖ")
        Kind.GEAR -> listOf("Передача", "КПП")
        Kind.FUEL -> listOf("Топливо")
        Kind.DOORS -> listOf("Двери")
        Kind.ENERGY -> listOf("В батарею")
        Kind.CAMERA -> listOf("Камера")
        Kind.MEDIA -> listOf("Медиа")
    }

    fun title(kind: Kind): String = labels(kind).first()

    /**
     * Самое широкое обычное значение: кегль подбирается по нему, поэтому не прыгает, когда 9 сменяется на 10.
     */
    fun sample(kind: Kind): String = when (kind) {
        Kind.CLOCK -> "88:88"
        Kind.SPEED -> "188"
        Kind.POWER, Kind.CONSUMPTION -> "−188 кВт"
        Kind.BATTERY, Kind.FUEL -> "100%"
        Kind.TEMP, Kind.CLIMATE -> "−28°C"
        Kind.COOLANT -> "108°C"
        Kind.VOLTAGE -> "488 В"
        Kind.RANGE -> "1888 км"
        Kind.TACHO -> "0000"
        Kind.RPM -> "8888"
        Kind.GEAR -> "88?"
        Kind.ENERGY -> "188.8 кВт"
        Kind.CAMERA -> "888 м"
        Kind.BRAKE, Kind.DOORS, Kind.MEDIA -> NONE
    }

    /** Оценка ширины строки без Android: доля кегля на знак, с запасом. Рисование меряет точно. */
    private fun advance(s: String): Float = s.fold(0f) { a, c ->
        a + when {
            c.isDigit() || c == '−' || c == '≈' || c == '—' -> 0.58f
            c == ' ' || c in ".,:·" -> 0.28f
            c == '%' || c == 'м' || c == 'М' -> 0.82f
            else -> 0.64f
        }
    }

    fun width(raw: String, size: Float): Float = split(raw).let {
        size * (advance(it.main) + if (it.unit.isEmpty()) 0f
        else ClusterCardStyle.UNIT_GAP_K + advance(it.unit) * ClusterCardStyle.UNIT_K)
    }

    internal fun fmt(pattern: String, v: Double): String {
        val s = String.format(Locale.ROOT, pattern, v)
        // «−0 кВт» читается как ошибка.
        return (if (s.startsWith("-") && s.none { it in '1'..'9' }) s.drop(1) else s).replace('-', '−')
    }
}

/** Данные одного кадра слоя: заполняются из vehicle.json (`:cluster`) или из потока (основной процесс). */
data class ClusterData(
    val fresh: Boolean = false,
    val time: String = "--:--",
    /** Варианты текста камеры, от полного к короткому. */
    val navi: List<String> = listOf(ClusterCardText.NONE),
    val speed: Int? = null,
    val gear: String = ClusterCardText.NONE,
    val gearKnown: Boolean = false,
    val powerKw: Double? = null,
    val soc: Double? = null,
    /** С поправкой показа. */
    val cabinC: Double? = null,
    val voltage: Double? = null,
    val climateC: Double? = null,
    val range: RangeSignals.Range = RangeSignals.Range(null, null, null),
    val fuel: Double? = null,
    val engineRpm: Double? = null,
    val rpmProven: Boolean? = null,
    val coolant: Double? = null,
    val brake: BrakeCaption.Card = BrakeCaption.Card(BrakeLampState.UNKNOWN, BrakeCaption.Lines(BrakeCaption.NO_DATA, null)),
    val brakePedal: Boolean? = null,
    val doors: DoorState? = null,
    val moving: Boolean = false,
    val sourceAgeMs: Long? = null,
    val sourceTimeMs: Long? = null,
    val sourceSeq: Long = 0L
) {
    companion object {
        /** Для редактора без машины: правдоподобные числа, чтобы оценить вид. На приборку не попадают. */
        val SAMPLE = ClusterData(
            fresh = true, time = "12:48", navi = listOf("320 м · ≤ 60", "320 м"), speed = 64, gear = "D", gearKnown = true,
            powerKw = -12.0, soc = 64.0, cabinC = 22.0, voltage = 352.0, climateC = 22.0,
            range = RangeSignals.Range(684, 72, 612), fuel = 58.0, engineRpm = 1450.0, rpmProven = true, coolant = 84.0,
            brake = BrakeCaption.of(true, true, null, false, null),
            brakePedal = true,
            doors = DOOR_PREVIEW
        )
    }
}

/** Что нарисовать в карточке. */
data class ClusterCardContent(
    val kind: Kind,
    val labels: List<String> = ClusterCardText.labels(kind),
    /** Варианты значения от полного к короткому. */
    val values: List<String> = listOf(ClusterCardText.NONE),
    val sub: String? = null,
    /** Отдельная подпись «Тормоза» — автостопы или ПТФ, от полной к короткой; пусто — нет. */
    val feature: List<String> = emptyList(),
    /** Приглушить: данных нет или это не показание. */
    val muted: Boolean = true,
    val bar: Float? = null,
    val glyph: ClusterGlyph.State = ClusterGlyph.NO_DATA,
    val brake: BrakeLampState = BrakeLampState.UNKNOWN,
    val doors: DoorState? = null,
    val moving: Boolean = false,
    val sourceAgeMs: Long? = null,
    val tach: TachometerSnapshot? = null,
    val engine: TachometerSnapshot? = null,
    val smooth: WidgetSmoothing.Input? = null,
    val energyRegen: Boolean = false
) {
    val description: String
        get() = "${ClusterCardText.title(kind)}: ${values.first()}" + (sub?.let { ", $it" } ?: "") + (feature.firstOrNull()?.let { "; $it" } ?: "")

    companion object {
        fun of(kind: Kind, d: ClusterData): ClusterCardContent {
            val none = ClusterCardText.NONE
            fun num(v: Double?, pattern: String): String = v?.takeIf { d.fresh && !it.isNaN() }
                ?.let { ClusterCardText.fmt(pattern, it) } ?: none
            fun card(text: String, muted: Boolean = text == none) = ClusterCardContent(kind, values = listOf(text), muted = muted)
            return when (kind) {
                Kind.CLOCK -> card(d.time, muted = false)
                Kind.CAMERA -> ClusterCardContent(kind, values = d.navi, muted = d.navi.first() == none)
                Kind.SPEED -> card(d.speed?.takeIf { d.fresh && it >= 0 }?.toString() ?: none)
                Kind.GEAR -> card(if (d.fresh) d.gear else none, muted = !d.fresh || !d.gearKnown)
                Kind.POWER, Kind.CONSUMPTION -> card(num(d.powerKw, "%.0f кВт"))
                Kind.BATTERY -> card(num(d.soc?.takeIf { it >= 0.0 }, "%.0f%%"))
                Kind.TEMP -> card(num(d.cabinC, "%.0f°C"))
                Kind.VOLTAGE -> card(num(d.voltage?.takeIf { it > 0 }, "%.0f В"))
                Kind.CLIMATE -> card(num(d.climateC?.takeIf { it > 0 }, "%.0f°C"))
                Kind.RANGE -> card(if (d.fresh) RangeSignals.formatTotal(d.range) else none).copy(
                    sub = d.range.takeIf { d.fresh && (it.ev != null || it.fuel != null) }?.let(RangeSignals::formatParts)
                )
                Kind.FUEL -> card(if (d.fresh) RangeSignals.formatFuel(d.fuel) else none)
                    .copy(bar = if (d.fresh) RangeSignals.fuelFraction(d.fuel) else null)
                // «выкл» и «0?» — не показание оборотов: приглушены.
                Kind.RPM -> if (!d.fresh) card(none) else card(
                    EngineRpmCard.text(d.engineRpm, d.rpmProven),
                    muted = EngineRpmCard.state(d.engineRpm, d.rpmProven) != EngineRpmCard.State.ON
                ).copy(
                    engine = TachometerSnapshot(
                        fresh = d.fresh,
                        rpm = d.engineRpm,
                        rpmProven = d.rpmProven,
                        coolant = d.coolant,
                        brake = d.brakePedal,
                        ageMs = d.sourceAgeMs,
                        live = d.sourceAgeMs != null,
                        sourceTimeMs = d.sourceTimeMs
                    )
                )
                Kind.COOLANT -> card(
                    if (d.fresh) EngineSignals.formatCoolant(d.coolant).let { if (it == "-") none else it.replace('-', '−') } else none
                )
                Kind.ENERGY -> if (d.fresh) energy(d) else card(none)
                Kind.BRAKE -> ClusterCardContent(
                    kind, values = listOf(d.brake.lines.label), sub = d.brake.lines.note, feature = BrakeCaption.featureLabels(d.brake.lines.feature),
                    muted = d.brake.state == BrakeLampState.IDLE || d.brake.state == BrakeLampState.UNKNOWN,
                    brake = d.brake.state
                )
                Kind.TACHO -> {
                    val tach = TachometerSnapshot(
                        fresh = d.fresh,
                        rpm = d.engineRpm,
                        rpmProven = d.rpmProven,
                        coolant = d.coolant,
                        brake = d.brakePedal,
                        ageMs = d.sourceAgeMs,
                        live = d.sourceAgeMs != null,
                        sourceTimeMs = d.sourceTimeMs
                    )
                    val frame = Tachometer.staticFrame(tach)
                    ClusterCardContent(
                        kind,
                        values = listOf(frame.rpmText),
                        sub = if (d.fresh) Tachometer.engineLabel(frame.engine) else null,
                        muted = frame.rpm == null,
                        tach = tach
                    )
                }
                Kind.DOORS -> {
                    val s = d.doors.takeIf { d.fresh }
                    ClusterCardContent(
                        kind, values = doorTexts(s), sub = DoorStatus.note(s), muted = s?.anyOpen != true,
                        doors = s, moving = d.moving
                    )
                }
                Kind.MEDIA -> card(none)
            }.copy(glyph = ClusterGlyph.state(kind, d), smooth = WidgetSmoothing.input(kind, d))
        }

        /** Режим — в подписи («Рекуперация»), в значении только число: иначе оно не помещается. */
        private fun energy(d: ClusterData): ClusterCardContent {
            val rpm = d.engineRpm
            val engineOff = rpm != null && rpm <= VehicleGateway.ENGINE_ON_RPM_HV
            // Мощность только батарейная: сигнала мощности привода и генератора нет.
            val kw = d.powerKw
            val labels = when {
                kw == null || kw in -0.5..0.5 -> ClusterCardText.labels(Kind.ENERGY)
                kw > 0.5 -> listOf("Расход ВВБ", "Расход")
                engineOff && (d.speed ?: 0) > 0 -> listOf("Рекуперация", "Рекуп.")
                // Не «Заряд»: так подписан процент батареи рядом.
                else -> ClusterCardText.labels(Kind.ENERGY)
            }
            val shown = kw?.let { if (it in -0.5..0.5) 0.0 else kotlin.math.abs(it) }
            val text = shown?.let { ClusterCardText.fmt("%.1f кВт", it) } ?: ClusterCardText.NONE
            return ClusterCardContent(
                Kind.ENERGY, labels, listOf(text), muted = kw == null,
                energyRegen = engineOff && (d.speed ?: 0) > 0
            )
        }

        private fun doorTexts(s: DoorState?): List<String> {
            val full = DoorStatus.label(s)
            if (s?.anyOpen != true) return listOf(full)
            val n = s.openDoors + listOf(s.trunk, s.frunk).count { it == true }
            return if (n > 1) listOf(full, "Открыто: $n") else listOf(full)
        }
    }
}
