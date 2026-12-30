package com.evolute.evodeck.core

import android.content.Context
import com.evolute.evodeck.core.wheel.WheelVoice
import java.io.IOException

/**
 * «Вернуть звук ассистента» (docs/MUTE-VOICE.md): одним действием снять всё, чем EvoDeck глушит голос, — AppOps ассистента, `evo-voice`, хук
 * фраз в Настройках, `evo-avmvoice` — и выключить оба тумблера глушения. Список фраз, получатель кнопки голоса и «Не глушить выбранный
 * ассистент» остаются как были.
 *
 * Порядок важен. Сначала тумблеры и запись «EvoDeck менял AppOps» — на диск, потом машина: где бы ни оборвалось (ADB, питание, процесс),
 * [VoiceMutes] знает, что доделать. Шаги друг от друга не зависят: отказ одного остальных не отменяет. Уже выключенное не трогаем.
 * Чужой запрет называем и оставляем.
 */
object VoiceReturn {

    const val ACTION_ID = "voice_return"
    const val TITLE = "Вернуть звук ассистента"
    /** Шагов несколько, у каждого свои повторы; дольше человеку не ждать — доделает хранитель. */
    private const val BUDGET_MS = 90_000L
    private const val COMMAND_MS = 30_000L
    private const val ADB_MS = 25_000L

    /** Из экрана: поднять ADB, если лежит, и выполнить. Не из главного потока. */
    fun run(ctx: Context): VoiceReturnPlan.Report {
        val app = ctx.applicationContext
        val total = Deadline.after(BUDGET_MS)
        return run(app, prepare = { Applier.adbReady(app, total.within(ADB_MS)) }) { cmd ->
            if (total.expired) throw IOException("вышло время")
            Applier.shell(app, cmd, total.within(COMMAND_MS))
        }
    }

    /** [prepare] — после тумблеров: даже если ADB не поднимется, глушить EvoDeck больше не будет. */
    @Synchronized
    internal fun run(ctx: Context, prepare: () -> Unit = {}, shell: (String) -> String): VoiceReturnPlan.Report {
        val app = ctx.applicationContext
        val assistantWas = MuteVoiceBridge.isEnabled(app)
        val phrasesWas = CarVoiceBridge.isEnabled(app)
        MuteVoiceBridge.disarm(app, assistantWas)
        runCatching(prepare)
        // Два сбоя подряд — ADB нет: остальные шаги не ждут каждый свой срок.
        var lost = 0
        val sh = { cmd: String ->
            if (lost >= 2) throw IOException("ADB не отвечает")
            try {
                shell(cmd).also { lost = 0 }
            } catch (t: Throwable) {
                lost++
                throw t
            }
        }
        fun look() = runCatching { VoiceMutePlan.parse(sh(VoiceMutePlan.readCommand())) }.getOrNull()
        val before = look()
        val steps = MuteVoiceBridge.giveBack(app, assistantWas, before, sh) + CarVoiceBridge.giveBack(app, before, sh)
        val after = look()
        val report = VoiceReturnPlan.Report(
            VoiceReturnPlan.verify(steps, after), after != null, assistantWas, phrasesWas, MuteVoiceBridge.keepsChosen(app),
            WheelVoice.target(app) == WheelVoice.TARGET_SYSTEM, runCatching { WheelVoice.configuredLabel(app) }.getOrDefault(WheelVoice.target(app))
        )
        Journal.line("$TITLE: ${report.journal()}")
        return report
    }
}

/** Итог действия словами (JVM-тесты без Android). */
object VoiceReturnPlan {

    enum class Part(val title: String) {
        ASSISTANT("Ассистент"),
        OBSERVER("Журнал речи (evo-voice)"),
        PHRASES("Фразы машины (хук в Настройках)"),
        PARKING("Автопарковка (evo-avmvoice)")
    }

    enum class Did(val mark: String) {
        RETURNED("✓"),
        /** Было выключено до нас: ничего не делали. */
        ALREADY("•"),
        /** Запрет ставил не EvoDeck: не тронут. */
        FOREIGN("!"),
        /** Такого приложения на машине нет. */
        ABSENT("•"),
        FAILED("✗")
    }

    data class Step(val part: Part, val did: Did, val detail: String)

    /** Команда ответила «готово», а машина показывает обратное — верим машине. */
    fun verify(steps: List<Step>, after: VoiceMutePlan.State?): List<Step> = if (after == null) steps else steps.map { s ->
        val still = when (s.part) {
            // AppOps проверен живым ответом: в файл система пишет его позже.
            Part.ASSISTANT -> null
            Part.OBSERVER -> "процесс ещё жив, pid ${after.voicePids.joinToString()}".takeIf { after.voicePids.isNotEmpty() }
            Part.PHRASES -> "хук всё ещё глушит: ${after.hookSet}".takeIf { after.hookSet !in setOf(null, "0") }
            Part.PARKING -> "процесс ещё жив, pid ${after.avmPids.joinToString()}".takeIf { after.avmPids.isNotEmpty() }
        }
        if (still == null || s.did == Did.FAILED) s else s.copy(did = Did.FAILED, detail = still)
    }

    /**
     * [checked] — итог прочитан с машины после действия. [assistantWas], [phrasesWas] — тумблеры до него; [keepChosen] — «Не глушить
     * выбранный ассистент»; [onButton] — кнопка голоса вызывает штатного ассистента, иначе — [target].
     */
    data class Report(
        val steps: List<Step>, val checked: Boolean, val assistantWas: Boolean, val phrasesWas: Boolean, val keepChosen: Boolean,
        val onButton: Boolean, val target: String
    ) {
        private fun did(p: Part) = steps.first { it.part == p }.did
        val failed get() = steps.any { it.did == Did.FAILED }

        fun title(): String = when (did(Part.ASSISTANT)) {
            Did.FAILED -> "Звук ассистента пока не вернулся"
            Did.FOREIGN -> "Ассистента глушит не EvoDeck"
            Did.ABSENT -> "Штатного ассистента на машине нет"
            Did.RETURNED -> if (failed) "Звук ассистента возвращён, остальное — не всё" else "Звук ассистента возвращён"
            Did.ALREADY -> when {
                failed -> "Ассистент не заглушён, но остальное вернулось не всё"
                steps.any { it.did == Did.RETURNED } || assistantWas || phrasesWas -> "Ассистент не заглушён, глушение выключено"
                else -> "EvoDeck ничего не глушит"
            }
        }

        private fun toggles(): String {
            val off = listOfNotNull("«Глушить голос штатного ассистента»".takeIf { assistantWas }, "«Глушить только подсказки машины»".takeIf { phrasesWas })
            return if (off.isEmpty()) "Тумблеры глушения и так были выключены." else "Выключено: ${off.joinToString(" и ")}."
        }

        fun text(): String = buildList {
            steps.forEach { add("${it.did.mark} ${it.part.title}: ${it.detail}") }
            add("")
            add(toggles() + if (phrasesWas) " Список фраз сохранён." else "")
            if (failed) add("Остальное EvoDeck вернёт сам за несколько минут, когда ответит ADB. Не вернул — перезагрузите ГУ.")
            else if (!checked) add("Проверить итог на машине не удалось: ADB не ответил. EvoDeck проверит сам.")
            if (did(Part.ASSISTANT) !in setOf(Did.ABSENT, Did.FAILED)) add(
                if (onButton) "Кнопка голоса вызывает штатного ассистента."
                else "Кнопка голоса вызывает не его: $target. Меняется в «Куда голос с руля»."
            )
            if (!keepChosen) add("«Не глушить выбранный ассистент» выключен: если снова включить глушение, замолчит и выбранный.")
        }.joinToString("\n")

        /** Одна строка: что сделано с каждым и что было до этого. */
        fun journal(): String = title() + " — " + steps.joinToString("; ") { "${it.part.title}: ${word(it.did)}, ${it.detail}" } +
            "; тумблеры до: ассистент ${onOff(assistantWas)}, подсказки ${onOff(phrasesWas)}; кнопка голоса: $target; " +
            "«не глушить выбранный»: ${onOff(keepChosen)}" + if (checked) "" else "; итог не проверен"

        private fun onOff(v: Boolean) = if (v) "вкл" else "выкл"

        private fun word(d: Did) = when (d) {
            Did.RETURNED -> "возвращено"
            Did.ALREADY -> "и так выключено"
            Did.FOREIGN -> "не тронуто, запрет чужой"
            Did.ABSENT -> "нет на машине"
            Did.FAILED -> "НЕ возвращено"
        }
    }
}
