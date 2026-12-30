package com.evolute.evodeck.core

import android.service.notification.NotificationListenerService

/** Слушает медиасессии; доступ включается в настройках «Доступ к уведомлениям». */
class MediaListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        MediaMonitor.onListenerConnected(applicationContext)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        MediaMonitor.onListenerDisconnected()
    }
}
