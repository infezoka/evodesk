package com.evolute.evodeck.core

/**
 * Чтение и self-heal настройки `adb_enabled` без `settings get/put` на критическом пути.
 *
 * Проверено на F515 20.12.2026: `settings get global adb_enabled` (binder в system_server
 * через `cmd settings`) под нагрузкой выполняется ~38 с, раньше висел >2 мин — из-за
 * этого `AdbShell.checkAdb` падал в Down и `ensureAdb` уходил в DoIP-рутину при живом adbd.
 * Поэтому значение читается прямо из `settings_global.xml` (Android 11 хранит его в XML,
 * чтение — доли секунды), а включение запускается в фоне и не ждётся.
 */
object AdbEnabledPolicy {

    /** Файл глобальных настроек пользователя 0 (Android 11, обычный XML, не ABX). */
    const val SETTINGS_FILE = "/data/system/users/0/settings_global.xml"

    /** Быстрое чтение: без binder, пусто — файл не читается (adbd не от root) или ключа нет. */
    const val READ_CMD =
        "grep -o 'name=\"adb_enabled\" value=\"[^\"]*\"' $SETTINGS_FILE 2>/dev/null"

    /**
     * Включение в фоне: shell возвращается сразу, медленный `settings put` доживает сам
     * (проверено: фоновый процесс переживает закрытие adb shell). Срок 90 с (под нагрузкой команда
     * шла ~38 с): без него зависшие процессы копились бы, по одному за срабатывание.
     */
    val HEAL_CMD =
        "(${BinderCmd.PROBE}${BinderCmd.part("settings put global adb_enabled 1", 90)}; setprop persist.adb.tcp.port 5555) " +
            "</dev/null >/dev/null 2>&1 &"

    private val VALUE = Regex("value=\"([^\"]*)\"")

    /** Значение из вывода [READ_CMD]; "" — неизвестно. */
    fun parse(output: String): String =
        VALUE.find(output)?.groupValues?.get(1)?.trim().orEmpty()

    /** Self-heal нужен, если значение не подтверждено как 1 (в т.ч. неизвестно). */
    fun needsHeal(value: String): Boolean = value != "1"
}
