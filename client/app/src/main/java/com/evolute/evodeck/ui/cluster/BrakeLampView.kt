package com.evolute.evodeck.ui.cluster

import android.graphics.Canvas
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoIcons

/** Что показывает индикатор тормоза. */
enum class BrakeLampState { UNKNOWN, IDLE, BRAKE, REGEN }

/** Палитра виджета тормоза из текущего скина приборки. */
class BrakePalette(
    val brake: Int,
    val warn: Int,
    val idle: Int,
    val glassTop: Int,
    val glassBottom: Int,
    val glassLine: Int,
    val body: Int
) {
    companion object {
        /** Старые цвета EvoTheme (для превью и вызовов без скина). */
        val DEFAULT = BrakePalette(
            brake = BrakeLamp.COLOR_BRAKE,
            warn = BrakeLamp.COLOR_WARN,
            idle = BrakeLamp.COLOR_IDLE,
            glassTop = 0xE6121830.toInt(),
            glassBottom = 0xE60B0F1E.toInt(),
            glassLine = 0x66252E4E,
            body = 0xCC0B0F1E.toInt()
        )

        /** Стекло и контур — как у соседних карточек темы, поэтому «Космос» отличается от [DEFAULT]. */
        fun of(s: ClusterSkin): BrakePalette = BrakePalette(
            brake = s.danger,
            warn = s.warn,
            idle = s.muted,
            glassTop = s.cardTop,
            glassBottom = s.cardBottom,
            glassLine = ClusterSkin.withAlpha(s.outline, 0x3D),
            body = ClusterSkin.withAlpha(s.cardBottom, 0xCC)
        )
    }
}

/**
 * Логика и палитра индикатора тормоза/рекуперации. Общая для native-слоя
 * (:cluster) и Compose-превью. Цвета совпадают с EvoTheme, но заданы как Int,
 * чтобы View не зависел от Compose.
 */
object BrakeLamp {
    const val COLOR_BRAKE = 0xFFFF7E9B.toInt() // EvoDanger
    const val COLOR_IDLE = 0xFF8E9ABF.toInt()  // EvoMuted

    /** Тормоз важнее рекуперации: при нажатой педали всегда BRAKE. Педаль неизвестна — UNKNOWN: «не горят» было бы догадкой. */
    fun state(fresh: Boolean, brake: Boolean?, regen: Boolean): BrakeLampState = when {
        !fresh || brake == null -> BrakeLampState.UNKNOWN
        brake -> BrakeLampState.BRAKE
        regen -> BrakeLampState.REGEN
        else -> BrakeLampState.IDLE
    }

    /** Строки и их смысл — в [BrakeCaption]. */
    fun label(s: BrakeLampState): String = BrakeCaption.label(s)

    /**
     * Педаль нажата — акцент «горят». Рекуперация без стопов — предупреждение, но не красный:
     * красный на значке только для педали. Остальное приглушено. Цвета — из палитры скина.
     */
    fun color(s: BrakeLampState, palette: BrakePalette = BrakePalette.DEFAULT): Int = when (s) {
        BrakeLampState.BRAKE -> palette.brake
        BrakeLampState.REGEN -> palette.warn
        BrakeLampState.IDLE, BrakeLampState.UNKNOWN -> palette.idle
    }

    const val COLOR_WARN = 0xFFFFC57A.toInt()  // EvoWarn

    /**
     * Цвет подписи: сбой, сработавшая защита и «не горят» при рекуперации — жёлтым, остальное приглушено.
     * «Нет связи», «закрыто» и «нет» — не сбой: функция недоступна, штатные стопы работают.
     * Красным не красим никогда: красный на значке — только педаль тормоза.
     */
    fun noteColor(note: String, palette: BrakePalette = BrakePalette.DEFAULT): Int =
        if (note.contains("сбой") || note.contains("защита") || note.startsWith(BrakeCaption.NOT_LIT)) palette.warn
        else withAlpha(palette.idle, 0xCC)

    internal fun withAlpha(color: Int, a: Int): Int = (color and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)
}

/**
 * Значок тормоза — диск между колодками, как на штатных приборках. Состояние видно и по форме, не только по цвету: нажата — диск залит,
 * колодки прижаты; отпущена — контур с зазором; рекуперация — диск в стрелках возврата энергии; данных нет — пунктир.
 */
class BrakeLampPainter {

    /** Палитра скина; по умолчанию — прежние цвета EvoTheme. */
    var palette: BrakePalette = BrakePalette.DEFAULT
    /** Цвет свободной педали; null — приглушённый из палитры. На приборке — белый: серый там значит «нет данных». */
    var idle: Int? = null

    private val painter = EvoIconPainter()

    /** Значок по центру прямоугольника [iw]×[ih]. Фон и подписи — [ClusterCardPainter]. */
    fun drawIcon(c: Canvas, x0: Float, y0: Float, iw: Float, ih: Float, state: BrakeLampState) {
        val side = minOf(iw, ih)
        val color = idle?.takeIf { state == BrakeLampState.IDLE } ?: BrakeLamp.color(state, palette)
        painter.draw(
            c, icon(state), x0 + (iw - side) / 2f, y0 + (ih - side) / 2f, side,
            if (state == BrakeLampState.UNKNOWN) BrakeLamp.withAlpha(color, 0x99) else color
        )
    }

    companion object {
        fun icon(state: BrakeLampState): EvoIcon = when (state) {
            BrakeLampState.BRAKE -> EvoIcons.brakeOn
            BrakeLampState.REGEN -> EvoIcons.brakeRegen
            BrakeLampState.IDLE -> EvoIcons.brakeOff
            BrakeLampState.UNKNOWN -> EvoIcons.brakeUnknown
        }
    }
}
