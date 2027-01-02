package com.evolute.evodeck.core

import android.content.Context
import com.evolute.evodeck.feature.Feature
import java.io.File
import java.io.IOException

/** Общее место применения фичи — используют и дашборд, и внешний API. */
object Applier {
    @Volatile private var shared: AdbShell? = null

    /** Одно переиспользуемое соединение на всё приложение (дашборд, API, boot). */
    private fun client(ctx: Context): AdbShell =
        shared ?: synchronized(this) {
            shared ?: AdbShell(ctx.applicationContext).also { shared = it }
        }

    /** Прямой вызов apply-скрипта (для модулей с отдельным протоколом, например кнопок руля). */
    fun applyScript(ctx: Context, script: String, vararg args: String): String =
        client(ctx).apply(script, *args)

    /** То же с общим сроком (например, AVAS после перезагрузки не должен ждать DoIP вечно). */
    fun applyScript(ctx: Context, script: String, deadline: Deadline, vararg args: String): String =
        client(ctx).apply(deadline, script, *args)

    /** Root-shell без прямого AdbShell в UI. */
    fun shell(ctx: Context, cmd: String, deadline: Deadline = Deadline.NONE): String =
        client(ctx).shell(deadline, cmd)

    /** Передать файл на устройство под root без передачи содержимого в argv shell. */
    fun pushFile(ctx: Context, local: File, remote: String, mode: Int, deadline: Deadline = Deadline.NONE): String? =
        client(ctx).ensureAdb(deadline).pushError(local, remote, mode)

    /** Проверка, что root-ADB поднимается (preflight). */
    fun adbReady(ctx: Context, deadline: Deadline = Deadline.NONE): Boolean = runCatching {
        client(ctx).ensureAdb(deadline)
        true
    }.getOrDefault(false)

    fun applyFeature(
        ctx: Context,
        feature: Feature,
        on: Boolean,
        deadline: Deadline = Deadline.NONE
    ): String {
        // Чисто клиентская настройка: скрипта нет, на ГУ ничего не меняется.
        if (feature.id == com.evolute.evodeck.core.autostart.SelfLaunch.FEATURE_ID) {
            com.evolute.evodeck.core.autostart.SelfLaunch.setEnabled(ctx, on)
            return if (on) "откроется после загрузки" else "не будет открываться сам"
        }
        if (feature.id == ScriptLogs.FEATURE_ID) {
            if (!ScriptLogs.setEnabled(ctx, on)) throw IOException("не удалось переключить логи скриптов")
            return if (on) "подробные логи скриптов включены" else "подробные логи скриптов выключены"
        }
        // Обложка трека на приборке: штатная карточка media.listen через нативный хук (CoverBridge).
        if (feature.id == CoverBridge.FEATURE_ID) return CoverBridge.apply(ctx, on)
        // USB-модем: тумблер хранит enabled в features/f_modem, обвязка — evo-modem-apply.sh.
        if (feature.id == com.evolute.evodeck.core.modem.ModemStore.FEATURE_ID) {
            return com.evolute.evodeck.core.modem.ModemController.applyToggle(ctx, on, deadline)
        }
        // AVAS: вендорные ключи Settings.Global + HIDL setAvasMode (AvasBridge).
        if (feature.id == com.evolute.evodeck.core.avas.AvasBridge.FEATURE_ID) {
            return com.evolute.evodeck.core.avas.AvasBridge.apply(ctx, on)
        }
        if (feature.id == InstallAutoGrant.FEATURE_ID) return InstallAutoGrant.apply(ctx, on)
        // «Плюс в номерах»: ptrace-хук в звонилке (evo-dialplus-apply.sh), без сброса звонка.
        if (feature.id == com.evolute.evodeck.core.dialplus.DialPlus.FEATURE_ID) {
            return com.evolute.evodeck.core.dialplus.DialPlus.set(ctx, on)
        }
        val shell = client(ctx)
        // «Полный экран EvoDeck»: policy_control для EvoDeck + скрытие полос SeresSystemUI.
        if (feature.id == com.evolute.evodeck.core.fullscreen.EvoFullscreen.FEATURE_ID) {
            return com.evolute.evodeck.core.fullscreen.EvoFullscreen.set(shell.ensureAdb(deadline), ctx, on)
        }
        // «Глушить голос штатного ассистента»: AppOps PLAY_AUDIO без скрипта и нативно.
        if (feature.id == MuteVoiceBridge.FEATURE_ID) {
            return MuteVoiceBridge.set(ctx, on) { cmd -> shell.shell(deadline, cmd) }
        }
        // «Не глушить выбранный ассистент»: сам ничего не глушит; пока глушение выключено, ADB не нужен.
        if (feature.id == MuteVoiceBridge.KEEP_ID) {
            return MuteVoiceBridge.setKeepChosen(ctx, on) { cmd -> shell.shell(deadline, cmd) }
        }
        // «Глушить только подсказки машины»: выбранные фразы Настроек и автопарковки (CarVoiceBridge).
        if (feature.id == CarVoiceBridge.FEATURE_ID) {
            val note = CarVoiceBridge.set(ctx, on) { cmd -> shell.shell(deadline, cmd) }
            return if (on) "$note. Список — в «Громкость системных звуков»" else note
        }
        if (feature.script.isBlank()) {
            throw IOException("у фичи нет apply-скрипта: ${feature.id}")
        }
        val args = (if (on) feature.onArgs else feature.offArgs).toTypedArray()
        return ApplyReply.result(feature.script, shell.apply(deadline, feature.script, *args))
    }
}
