package com.evolute.evodeck.ui.home

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import com.evolute.evodeck.core.DoorState
import com.evolute.evodeck.ui.theme.EvoIcon
import com.evolute.evodeck.ui.theme.EvoIcons

private val IconStroke = Stroke(width = EvoIcons.STROKE, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** Иконка из [EvoIcons] одним цветом. */
@Composable
internal fun LineIcon(icon: EvoIcon, color: Color, size: Dp, modifier: Modifier = Modifier) {
    // Полупрозрачный цвет — слоем на всю иконку: иначе там, где линия заходит на диск, было бы темнее.
    val layered = color.alpha < 1f && icon.solid.isNotEmpty() && icon.stroke.isNotEmpty()
    val tint = if (layered) color.copy(alpha = 1f) else color
    Spacer(modifier.size(size).then(if (layered) Modifier.alpha(color.alpha) else Modifier).drawBehind {
        val k = this.size.minDimension / EvoIcons.GRID
        scale(k, k, pivot = Offset.Zero) {
            icon.solidPath?.let { drawPath(it, tint) }
            icon.strokePath?.let { drawPath(it, tint, style = IconStroke) }
        }
    })
}

/** Прежнее имя набора на экранах. */
internal typealias LineIcons = EvoIcons

/** Иконка карточки главного экрана; null — у карточки приложения или папки своя, от пакета. */
internal fun widgetIcon(w: HomeWidget): EvoIcon? = when (w.kind) {
    WidgetKind.STATUS -> EvoIcons.car
    WidgetKind.MEDIA -> EvoIcons.media
    WidgetKind.CLIMATE -> EvoIcons.snow
    WidgetKind.FOG -> EvoIcons.fogRear
    WidgetKind.BATTERY -> EvoIcons.battery
    WidgetKind.DOORS -> EvoIcons.doorsClosed
    WidgetKind.WEATHER -> EvoIcons.partlyCloudy
    WidgetKind.QUICK -> EvoIcons.settings
    WidgetKind.TRIP -> EvoIcons.route
    WidgetKind.RANGE -> EvoIcons.road
    WidgetKind.CAMERA -> EvoIcons.cam
    WidgetKind.FAVORITES -> EvoIcons.star
    WidgetKind.FOLDER -> EvoIcons.folder
    WidgetKind.SEAT -> EvoIcons.seat
    WidgetKind.SEATS -> EvoIcons.seatHeat3
    WidgetKind.BRAKE -> EvoIcons.brakeOff
    WidgetKind.VOLUME -> EvoIcons.sound
    WidgetKind.TIRES -> EvoIcons.tire
    WidgetKind.CHARGE -> EvoIcons.bolt
    // Копии получают суффикс «_<время>».
    WidgetKind.APP, WidgetKind.TOGGLE -> when (w.id.substringBefore('_')) {
        "nav" -> EvoIcons.nav
        "music" -> EvoIcons.music
        "phone" -> EvoIcons.phone
        "cams" -> EvoIcons.cam360
        "apk" -> EvoIcons.packageBox
        "autostart" -> EvoIcons.power
        "perms" -> EvoIcons.shield
        else -> null
    }
}

/** Что открыто в машине: дверь важнее капота и багажника. */
internal fun doorIcon(d: DoorState): EvoIcon = when {
    d.openDoors > 0 -> EvoIcons.doorOpen
    d.frunk == true -> EvoIcons.hood
    d.trunk == true -> EvoIcons.trunk
    else -> EvoIcons.doorsClosed
}

/** Символ погоды из [com.evolute.evodeck.core.weather.WeatherClient.describe] → иконка; незнакомый код — облако. */
internal fun weatherIcon(symbol: String): EvoIcon = when (symbol) {
    "☀" -> EvoIcons.sun
    "⛅" -> EvoIcons.partlyCloudy
    "≋" -> EvoIcons.mist
    "☂" -> EvoIcons.rain
    "❄" -> EvoIcons.snowfall
    "⚡" -> EvoIcons.storm
    else -> EvoIcons.cloud
}

/** Иконка функции в разделах; null — берётся иконка раздела. */
internal fun featureIcon(id: String): EvoIcon? = when (id) {
    "apk_install" -> EvoIcons.packageBox
    "install_auto", "install_allow", "app_permissions" -> EvoIcons.shield
    "app_restart" -> EvoIcons.restart
    "catalog" -> EvoIcons.apps
    "self_launch", "app_autostart" -> EvoIcons.power
    "evodeck_fullscreen" -> EvoIcons.fullscreen
    "navi_camera" -> EvoIcons.cam
    "weather_location" -> EvoIcons.pin
    "acc_camrest" -> EvoIcons.moon
    "firmware_logs", "logs", "script_logs" -> EvoIcons.doc
    "backup" -> EvoIcons.archive
    "diagnostics" -> EvoIcons.pulse
    "adb_console" -> EvoIcons.terminal
    "security" -> EvoIcons.lock
    "thanks" -> EvoIcons.heart
    "voice_router", "voice_bridge", "voice_return", "voice_keep_chosen", "wheel_voice_target" -> EvoIcons.mic
    "volume_settings" -> EvoIcons.sound
    "mute_voice", "car_voice_mute", "avas_mute" -> EvoIcons.mute
    "dial_plus" -> EvoIcons.phone
    "cluster_skin" -> EvoIcons.palette
    "cluster_cover" -> EvoIcons.cover
    "wheel_remap", "wheel_keys" -> EvoIcons.wheel
    "fog_brake" -> EvoIcons.fogRear
    "climate_cal" -> EvoIcons.thermometer
    "seat_cards" -> EvoIcons.seatHeat3
    "scenes" -> EvoIcons.spark
    "trip_upload" -> EvoIcons.upload
    com.evolute.evodeck.core.modem.ModemStore.FEATURE_ID -> EvoIcons.cellular
    com.evolute.evodeck.core.modem.ModemStore.SETTINGS_ID -> EvoIcons.settings
    com.evolute.evodeck.core.modem.ModemStore.MESSAGES_ID -> EvoIcons.message
    else -> null
}
