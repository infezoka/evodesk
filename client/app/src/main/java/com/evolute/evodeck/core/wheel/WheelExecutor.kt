package com.evolute.evodeck.core.wheel

import android.content.Context
import com.evolute.evodeck.core.climate.ClimateResult
import com.evolute.evodeck.core.climate.ClimateRuntime
import com.evolute.evodeck.core.climate.ClimateSetpoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Выполнение назначения кнопки руля. Все быстрые действия — синхронно,
 * климат — в корутине [scope] (там suspend-запись в адаптер), чтобы не держать
 * ни поток сокета, ни main-лупер.
 *
 * [Outcome.detail] попадает в журнал: «что именно произошло».
 */
class WheelExecutor(
    context: Context,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = WheelLog::add,
    /** Голос выбранному помощнику: кнопка, молчит ли Sera, цель назначения. */
    private val voice: (Int, Boolean, String) -> WheelVoice.Result = { key, silent, arg ->
        WheelVoice.perform(context.applicationContext, key, silent, arg)
    }
) {
    data class Outcome(val ok: Boolean, val detail: String)

    private companion object {
        /** Для [WheelVoice.route]: действие, которое не должно запускаться вместе с Sera. */
        val OTHER_THAN_SERA = WheelVoice.Plan.App("", emptyList())
    }

    private val ctx: Context = context.applicationContext
    private val reactions by lazy { WheelMusicReaction(ctx, scope, log) }
    private val carModeLock = Mutex()

    /** [seraSilent] — для 231: Sera на нажатие не отвечает (см. [WheelVoice.route]). */
    fun perform(binding: WheelBinding, keyCode: Int, seraSilent: Boolean): Outcome {
        val action = binding.action
        if (action == WheelAction.NONE) return Outcome(false, "не назначено")
        if (!action.confirmed) {
            return Outcome(false, "команды нет на этой машине: ${action.title}")
        }
        return when (action) {
            WheelAction.NONE -> Outcome(false, "не назначено")

            WheelAction.APP -> launchApp(binding.arg)
            WheelAction.SCREEN -> {
                val screen = WheelScreen.byToken(binding.arg)
                    ?: return Outcome(false, "неизвестный экран: ${binding.arg}")
                val detail = WheelScreens.open(ctx, screen)
                if (detail.isEmpty()) Outcome(false, "экран не открылся: ${screen.title}")
                else Outcome(true, detail)
            }

            WheelAction.MEDIA_PLAY_PAUSE -> Outcome(true, WheelMedia.toggle(ctx))
            WheelAction.MEDIA_NEXT -> Outcome(true, WheelMedia.next(ctx))
            WheelAction.MEDIA_PREVIOUS -> Outcome(true, WheelMedia.previous(ctx))
            // Lite, если установлена, иначе ru.yandex.music.
            WheelAction.MUSIC_YANDEX -> launchApp(com.evolute.evodeck.core.MediaStarter.musicPackage(ctx))
            WheelAction.MUSIC_LIKE -> reactions.perform(MusicReaction.LIKE)
            WheelAction.MUSIC_DISLIKE -> reactions.perform(MusicReaction.DISLIKE)
            WheelAction.CAR_DRIVE_MODE -> carMode(
                "drive cycle", "режим езды", "режим езды: переключаю"
            )
            WheelAction.CAR_POWER_MODE -> carMode(
                "power toggle", "приоритет топлива", "электро ↔ приоритет топлива"
            )

            WheelAction.VOICE -> {
                val r = voice(keyCode, seraSilent, binding.arg)
                Outcome(r.ok, r.detail)
            }

            WheelAction.ASSISTANT -> assistant(keyCode, seraSilent)
            WheelAction.MUSIC_SEARCH ->
                if (WheelVoice.route(keyCode, OTHER_THAN_SERA, seraSilent) == WheelVoice.Route.BLOCKED) {
                    Outcome(false, "Sera ещё отвечает на кнопку — второе не запускаю")
                } else {
                    val r = com.evolute.evodeck.core.assist.AssistLaunch.musicSearch(ctx)
                    Outcome(r.ok, r.detail)
                }

            WheelAction.VOLUME_UP -> volume(VolumeStep.UP)
            WheelAction.VOLUME_DOWN -> volume(VolumeStep.DOWN)
            WheelAction.VOLUME_MUTE -> volume(VolumeStep.MUTE)

            else -> climate(action)
        }
    }

    /**
     * Команда машине идёт на IO: [com.evolute.evodeck.core.CarModeBridge.send] ждёт привязку
     * к адаптеру, а её колбэк приходит на главный поток. [carModeLock] выстраивает быстрые
     * нажатия: «следующий режим» читает текущий, и без очереди два нажатия прочитали бы одно значение.
     */
    private fun carMode(cmd: String, label: String, detail: String): Outcome {
        scope.launch {
            val r = carModeLock.withLock {
                withContext(Dispatchers.IO) { com.evolute.evodeck.core.CarModeBridge.send(ctx, cmd) }
            }
            log("$label: ${r.ifBlank { "нет ответа" }}")
        }
        return Outcome(true, detail)
    }

    /**
     * Штатный помощник независимо от получателя голоса. Если Sera на это нажатие уже отвечает
     * сама, второй раз не зовём. Итог root-команды придёт позже отдельной строкой журнала.
     */
    private fun assistant(keyCode: Int, seraSilent: Boolean): Outcome {
        if (WheelVoice.route(keyCode, WheelVoice.Plan.Sera, seraSilent) == WheelVoice.Route.STOCK_HANDLES) {
            return Outcome(true, "отвечает штатная Sera (EvoDeck ничего не запускает)" +
                (com.evolute.evodeck.core.assist.AssistLaunch.muted(ctx)?.let { "; $it" } ?: ""))
        }
        com.evolute.evodeck.core.assist.AssistLaunch.missing(ctx)?.let { return Outcome(false, it.detail) }
        WheelVoice.callSera(ctx, log)
        return Outcome(true, "запрос ушёл")
    }

    private enum class VolumeStep { UP, DOWN, MUTE }

    /**
     * Громкость музыки через `ICarAudio` (группа USAGE_MEDIA): на F515
     * `AudioManager.adjustStreamVolume` не меняет реальные потоки
     * (`mUseFixedVolume=true`). Скрипт идёт в фоне, чтобы не блокировать main.
     */
    private fun volume(step: VolumeStep): Outcome {
        when (step) {
            VolumeStep.UP -> com.evolute.evodeck.core.VolumeBridge.mediaStepAsync(ctx, up = true)
            VolumeStep.DOWN -> com.evolute.evodeck.core.VolumeBridge.mediaStepAsync(ctx, up = false)
            VolumeStep.MUTE -> com.evolute.evodeck.core.VolumeBridge.mediaMuteAsync(ctx)
        }
        return Outcome(
            true,
            when (step) {
                VolumeStep.UP -> "громкость +"
                VolumeStep.DOWN -> "громкость −"
                VolumeStep.MUTE -> "звук выключен/включён"
            }
        )
    }

    private fun launchApp(pkg: String): Outcome {
        val target = pkg.trim()
        if (target.isEmpty()) return Outcome(false, "приложение не выбрано")
        val intent = ctx.packageManager.getLaunchIntentForPackage(target)
            ?: return Outcome(false, "нет приложения $target")
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            ctx.startActivity(intent)
            Outcome(true, WheelLabels.appLabel(ctx, target))
        }.getOrElse { Outcome(false, "не удалось запустить $target: ${it.message}") }
    }

    /**
     * Климат: подтверждение владельца читается лениво (первый раз — через
     * локальный ADB, поэтому с задержкой), затем команда строится из свежего
     * снимка [com.evolute.evodeck.core.VehicleGateway] и уходит в
     * `ClimateController`.
     */
    private fun climate(action: WheelAction): Outcome {
        val control = action.climate
            ?: return Outcome(false, "не климат-действие: ${action.title}")
        if (!WheelClimate.hasCommand(action)) {
            return Outcome(false, WheelClimate.NO_COMMAND)
        }
        scope.launch {
            val controller = runCatching { ClimateRuntime.controller(ctx) }.getOrNull()
            if (controller == null) {
                log("климат: контроллер недоступен")
                return@launch
            }
            if (controller.confirmed.isEmpty()) {
                log("климат: читаю подтверждение владельца (может занять до 5 с)")
                runCatching { ClimateRuntime.refresh(ctx) }
            }
            runCatching { ClimateRuntime.refreshGate(ctx) }
            val vehicle = com.evolute.evodeck.core.VehicleGateway.state.value
            val state = WheelClimate.stateOf(vehicle)
            val availability = controller.availability(control, state)
            if (!availability.enabled) {
                log("климат: ${action.title} — ${availability.reason}")
                return@launch
            }
            val command = WheelClimate.command(action, state, ClimateSetpoint.load(ctx))
            if (command == null) {
                log("климат: ${action.title} — ${WheelClimate.describe(null)}")
                return@launch
            }
            when (val result = controller.execute(command, state)) {
                is ClimateResult.Sent ->
                    log("климат: ${action.title} ✓ ${result.cmd.control.label} = ${result.cmd.value}")
                is ClimateResult.Unknown ->
                    log("климат: ${action.title} ? ${result.reason}")
                is ClimateResult.Rejected ->
                    log("климат: ${action.title} отклонено — ${result.reason}")
                is ClimateResult.Failed ->
                    log("климат: ${action.title} ошибка — ${result.reason}")
            }
        }
        return Outcome(true, "${action.title} (запрос ушёл)")
    }
}
