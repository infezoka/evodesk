package com.evolute.evodeck.core.navi

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Читает радарные предупреждения Яндекс Навигатора через AccessibilityService.
 *
 * View-id экрана Навигатора: `alertradartitle`,
 * `alertradardescr`, `alertdist`, `alertspeed`, `alertcurspeed`,
 * `alertspeedkmh`; ограничение скорости — `text_speedlimit`.
 * Пакеты: `ru.yandex.yandexnavi` и `ru.yandex.yandexmaps`.
 *
 * Ничего не нажимает и не меняет в чужом UI: только читает текст и складывает
 * в [NaviMonitor]. Требует включения в «Специальные возможности».
 */
class NaviAccessibilityService : AccessibilityService() {

    private val packages = setOf(
        "ru.yandex.yandexnavi",
        "ru.yandex.yandexmaps"
    )

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val root = rootInActiveWindow ?: return
        val pkg = event?.packageName?.toString()?.takeIf { it in packages }
            ?: root.packageName?.toString()?.takeIf { it in packages }
            ?: return
        fun text(id: String): String? = runCatching {
            root.findAccessibilityNodeInfosByViewId("$pkg:id/$id")
                .firstOrNull()
                ?.text
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()

        val title = text("alertradartitle")
        val descr = text("alertradardescr")
        val distance = text("alertdist")
        val limit = text("text_speedlimit") ?: text("alertspeed")
        val current = text("text_speed_value") ?: text("alertcurspeed") ?: text("alertspeedkmh")
        // Пустой набор — тоже событие: так камера/знак гаснут по TTL, когда UI исчез.
        NaviMonitor.update(this, title, descr, distance, limit, current)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // После ребута в navi.json могла остаться камера прошлой поездки.
        NaviMonitor.clear(this)
    }

    override fun onDestroy() {
        NaviMonitor.clear(this)
        super.onDestroy()
    }

    override fun onInterrupt() = Unit
}
