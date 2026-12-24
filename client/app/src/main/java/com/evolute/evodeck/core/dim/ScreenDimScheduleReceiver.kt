package com.evolute.evodeck.core.dim

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Будильник ночного режима затемнения: применяет процент по расписанию и
 * ставит следующий будильник. Регистрируется только внутри приложения
 * (`exported=false`).
 */
class ScreenDimScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_TICK -> ScreenDim.onNightAlarm(context.applicationContext)
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> ScreenDim.onClockChanged(context.applicationContext)
        }
    }

    companion object {
        const val ACTION_TICK = "com.evolute.evodeck.action.SCREEN_DIM_TICK"
    }
}
