package com.evolute.evodeck.scenario

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.PlatformAdapterClient
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.ClimateLimits
import com.evolute.evodeck.core.climate.ClimateMath
import com.evolute.evodeck.core.climate.ClimateSignals
import com.evolute.evodeck.core.climate.ClimateSetpoint
import com.evolute.evodeck.core.climate.ClimateTuning
import com.evolute.evodeck.core.climate.HvacDaemon
import com.evolute.evodeck.core.seat.SeatCommand
import com.evolute.evodeck.core.seat.SeatCommands
import com.evolute.evodeck.core.seat.SeatZone

/**
 * Уставка из сценария → значение для `ID_HVAC_TEMP_FL` по тем же правилам, что у
 * карточки климата: сдвиг [ClimateTuning.shiftC], сетка 0,5 °C, клэмп 17…32.
 * Чистая функция, покрыта unit-тестом.
 */
internal fun scenarioTempWire(value: Double, tuning: ClimateTuning): String =
    ClimateMath.adapterTemp(tuning.wire(value) ?: value)

/** Выполнение действий сценариев через Android API и вендорские каналы EvoDeck. */
class AndroidActionSink(private val ctx: Context) : ActionSink {

    /** Пояснение к последнему действию этого потока (рантайм и кнопка «Проверить» — разные потоки). */
    private val detail = ThreadLocal<String?>()

    override fun lastDetail(): String? = detail.get()

    override fun execute(ruleId: String, action: Action): Boolean {
        detail.set(null)
        return when (action) {
            is Action.LaunchApp -> launch(ruleId, action.packages)
            is Action.Notify -> notify(action.text).also { if (!it) detail.set("уведомление не показано") }
            is Action.Media -> media(action.command).also { if (!it) detail.set("медиа-кнопка не отправлена") }
            is Action.Feature -> feature(ruleId, action.feature, action.value)
            is Action.Capability -> fail(ruleId, "функция EvoDeck ${action.id} в сценариях пока не подключена")
            is Action.SetSignal -> fail(ruleId, "запись сигналов запрещена каталогом")
            is Action.Assistant -> launched(ruleId, com.evolute.evodeck.core.assist.AssistLaunch.assistant(ctx))
            is Action.SearchYandexMusic -> launched(ruleId, com.evolute.evodeck.core.assist.AssistLaunch.musicSearch(ctx))
            is Action.Wait -> true       // паузу обрабатывает движок
        }
    }

    /** Отказ: в журнал и в [lastDetail] (карточка правила, результат «Проверить»). */
    private fun fail(ruleId: String, why: String): Boolean {
        detail.set(why)
        Journal.line("scenario $ruleId: $why")
        return false
    }

    private fun launched(ruleId: String, r: com.evolute.evodeck.core.assist.AssistLaunch.Result): Boolean {
        if (!r.ok) return fail(ruleId, r.detail)
        note(ruleId, r.detail)
        return true
    }

    /** Успех с пояснением («люк уже закрыт»): в журнал и в [lastDetail]. */
    private fun note(ruleId: String, what: String) {
        detail.set(what)
        Journal.line("scenario $ruleId: $what")
    }

    /** Открывает все выбранные приложения по очереди; успех — если открылось хотя бы одно. */
    private fun launch(ruleId: String, packages: List<String>): Boolean {
        if (packages.isEmpty()) return false
        var started = 0
        for (pkg in packages) {
            val ok = runCatching {
                val i = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return@runCatching false
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
                true
            }.getOrDefault(false)
            if (ok) started++ else Journal.line("scenario $ruleId: приложение $pkg не запущено")
            // Пауза между стартами, чтобы следующий startActivity не отменил предыдущий переход.
            if (ok && pkg != packages.last()) Thread.sleep(INTER_LAUNCH_MS)
        }
        if (started == 0) detail.set("ни одно приложение не запущено (не установлено или нет экрана запуска)")
        else if (started < packages.size) detail.set("запущено ${started} из ${packages.size}")
        return started > 0
    }

    /**
     * Функция автомобиля из [ScenarioFeatures]. Непроверенные команды выполняются только
     * при явном разрешении в редакторе; иначе действие считается невыполненным.
     */
    private fun feature(ruleId: String, id: String, value: Double): Boolean {
        val feature = ScenarioFeatures.byId(id)
            ?: return fail(ruleId, "неизвестная функция '$id'")
        if (!ScenarioFeatures.accepts(feature, value)) {
            return fail(ruleId, "$id — значение $value не из каталога")
        }
        if (feature.availability != FeatureAvailability.VERIFIED && !ScenarioSafety.allowUnverified(ctx)) {
            return fail(ruleId, "${feature.title} — непроверенная команда выключена (переключатель «Разрешить непроверенные команды»)")
        }
        return when (feature.command) {
            is FeatureCommand.Adapter -> adapter(ruleId, feature, value)
            is FeatureCommand.Write, is FeatureCommand.Press -> {
                // Климат/сиденья/окна — те же вендорские записи, что и на карточке:
                // без разрешения владельца сценарии их не выполняют.
                if (!com.evolute.evodeck.core.climate.ClimateRuntime.ownerPref(ctx)) {
                    return fail(ruleId, "${feature.title} — управление климатом не подтверждено владельцем (карточка климата)")
                }
                // Уставка водителя: через CarPropClimateTransport, чтобы сохранить AUTO
                // (прямая запись 0x21600285 в этой прошивке выключает AUTO).
                if (feature.id == "climate.temp") {
                    // Как карточка: уставка + смещение + компенсация датчика (сетка 0,5, 17…32).
                    // Читаем из хранилища: ClimateTuningRuntime настраивает только карточка,
                    // без неё в процессе было бы нулевое смещение.
                    val tuning = ClimateSetpoint.load(ctx)
                    val wire = scenarioTempWire(value, tuning)
                    Journal.line(
                        "scenario $ruleId: " + ClimateSetpoint.describe(value, tuning) +
                            (ClimateSetpoint.limitWarning(value, tuning)?.let { "; $it" } ?: "")
                    )
                    val reply = kotlinx.coroutines.runBlocking {
                        com.evolute.evodeck.core.climate.CarPropClimateTransport(ctx.applicationContext)
                            .set("ID_HVAC_TEMP_FL", wire)
                    }
                    if (!reply.ok) return fail(ruleId, "$id → ${reply.detail}")
                    return true
                }
                // Режим обдува: код режима + пауза + 0 — это делает транспорт климата.
                if (feature.id == ScenarioFeatures.AIRFLOW) {
                    val reply = kotlinx.coroutines.runBlocking {
                        com.evolute.evodeck.core.climate.CarPropClimateTransport(ctx.applicationContext)
                            .set("ID_HVAC_BLOWER_MODE", value.toInt().toString())
                    }
                    if (!reply.ok) return fail(ruleId, "$id → ${reply.detail}")
                    return true
                }
                // Обдув стекла — тумблер: значение = желаемое состояние, жмём только при отличии.
                if (feature.id == ScenarioFeatures.DEFROST) return defrost(ruleId, feature, value)
                // Сиденья — через общую очередь карточек: взаимоисключение подогрев/вентиляция
                // и общее состояние уровней (SeatLevelsRuntime) с карточками.
                SeatZone.ofFeature(feature.id)?.let { (zone, channel) ->
                    val r = kotlinx.coroutines.runBlocking {
                        SeatCommands.runner(ctx).run(
                            SeatCommand.Level(zone, channel, value.toInt(), "сценарий $ruleId: ${feature.title}", force = true)
                        )
                    }
                    if (!r.ok) return fail(ruleId, "$id → ${r.message}")
                    return true
                }
                val line = ScenarioFeatures.fifoLine(feature, value) ?: return fail(ruleId, "$id: нет команды")
                // Один общий клиент на процесс, а не новая ADB-сессия на каждое действие.
                val reply = HvacDaemon.shared(ctx).send(line)
                if (!reply.ok) return fail(ruleId, "$id → $line: ${reply.detail}")
                true
            }
        }
    }

    /**
     * Обдув стекла (`=1` включить, `=0` выключить). Клавиша `0x21400366` — тумблер,
     * поэтому сначала читаем статус `0x214004b7` из свежего снимка [VehicleGateway]
     * (ждём не дольше [DEFROST_STATE_WAIT_MS]) и нажимаем только если он отличается.
     * Нет свежего статуса — ничего не нажимаем: слепое нажатие могло бы выключить
     * уже включённый обдув (утренний сценарий раз в час переключал бы его).
     */
    private fun defrost(ruleId: String, feature: ScenarioFeature, value: Double): Boolean {
        val want = ScenarioFeatures.wantOn(value)
        val decision = ScenarioFeatures.toggleDecision(defrostStatus(), want)
        return when (decision) {
            ScenarioFeatures.ToggleDecision.SKIP -> {
                detail.set("обдув стекла уже ${if (want) "включён" else "выключен"}")
                true
            }
            ScenarioFeatures.ToggleDecision.UNKNOWN ->
                fail(ruleId, "${feature.id} — нет свежего статуса обдува стекла, не нажимаю")
            ScenarioFeatures.ToggleDecision.PRESS -> {
                val line = ScenarioFeatures.fifoLine(feature, value) ?: return fail(ruleId, "${feature.id}: нет команды")
                val reply = HvacDaemon.shared(ctx).send(line)
                if (!reply.ok) fail(ruleId, "${feature.id} → $line: ${reply.detail}") else true
            }
        }
    }

    /** Статус обдува стекла из свежего снимка; null — снимка нет или он старше STALE_MS. */
    private fun defrostStatus(): Boolean? {
        val end = System.currentTimeMillis() + DEFROST_STATE_WAIT_MS
        while (true) {
            val s = VehicleGateway.state.value
            val now = System.currentTimeMillis()
            val fresh = s.raw.isNotEmpty() && now - s.ts <= ClimateLimits.STALE_MS
            if (fresh) {
                val st = ClimateSignals.fromRaw(s.raw, s.ts)
                if (st.defrost != null) return st.defrost
            }
            if (now >= end) return null
            try {
                Thread.sleep(DEFROST_STATE_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    /**
     * Ключ адаптера через [PlatformAdapterClient] (binder из процесса EvoDeck, не холодный
     * `evo-adapter.sh`: там support=false и записи без эффекта). Успех — binder принял `set`;
     * readback только пишется в пояснение и не сверяется (двери отпираются асинхронно).
     * Люк «если открыт» сначала читает положение ([sunroofStatus]).
     */
    private fun adapter(ruleId: String, feature: ScenarioFeature, value: Double): Boolean {
        val args = ScenarioFeatures.adapterArgs(feature, value)
            ?: return fail(ruleId, "${feature.id}: нет команды адаптера")
        val key = args[1]
        val wire = args[2]
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            // bindService отдаёт binder в главный поток — ждать его там нельзя.
            return fail(ruleId, "${feature.id}: адаптер нельзя вызывать из главного потока")
        }
        var st: String? = null
        if (feature.id == ScenarioFeatures.SUNROOF_CLOSE_IF_OPEN) {
            val (status, src) = sunroofStatus()
            st = status?.let { "положение люка ${fmtNum(it)} ($src)" } ?: "положение люка: нет данных"
            when (ScenarioFeatures.sunroofDecision(status)) {
                ScenarioFeatures.CloseDecision.SKIP_CLOSED -> {
                    note(ruleId, "люк уже закрыт ($st) — команда не нужна")
                    return true
                }
                ScenarioFeatures.CloseDecision.CLOSE -> Journal.line("scenario $ruleId: люк открыт ($st) — закрываю")
                ScenarioFeatures.CloseDecision.CLOSE_UNSURE -> Journal.line("scenario $ruleId: $st — закрываю на всякий случай")
            }
        }
        val support = runCatching { PlatformAdapterClient.support(ctx, key) }.getOrNull()
        val reply = runCatching { PlatformAdapterClient.set(ctx, key, wire) }
            .getOrElse { PlatformAdapterClient.Reply(false, null, "${it.javaClass.simpleName}: ${it.message}") }
        if (!reply.ok) {
            return fail(ruleId, "${feature.id} → $key=$wire: адаптер не принял (${reply.note})".take(300))
        }
        val back = runCatching { PlatformAdapterClient.get(ctx, key) }.getOrNull()
        val info = buildString {
            append("адаптер: $key=$wire отправлено")
            append(", ответ=${reply.actual ?: "null"}")
            append(", readback=${back ?: "null"}")
            if (support != null) append(", support=$support")
            if (st != null) append(" ($st)")
        }
        note(ruleId, info.take(300))
        return true
    }

    /**
     * Положение люка для «закрыть, если открыт»: сначала `ID_VCH_ROOF_POSITION` из адаптера
     * (0 — закрыт, 100 — открыт), иначе `BCM_SUNROOFSTS` из потока машины. Источник — для журнала.
     */
    private fun sunroofStatus(): Pair<Double?, String> {
        val pos = runCatching { PlatformAdapterClient.get(ctx, ScenarioFeatures.ROOF_POSITION_KEY) }
            .getOrNull()?.trim()?.toDoubleOrNull()
        if (pos != null && !pos.isNaN()) return pos to ScenarioFeatures.ROOF_POSITION_KEY
        return freshRaw(ScenarioFeatures.SUNROOF_STATUS_ID) to ScenarioFeatures.SUNROOF_STATUS_ID
    }

    /**
     * Свежее (≤ [ClimateLimits.STALE_MS]) сырое значение сигнала из потока машины; ждём не
     * дольше [DEFROST_STATE_WAIT_MS] (поток мог только стартовать). null — данных нет.
     */
    private fun freshRaw(id: String): Double? {
        val end = System.currentTimeMillis() + DEFROST_STATE_WAIT_MS
        while (true) {
            val s = VehicleGateway.state.value
            val now = System.currentTimeMillis()
            if (s.raw.isNotEmpty() && now - s.ts <= ClimateLimits.STALE_MS) {
                val v = s.raw[id] ?: s.raw[id.lowercase()]
                if (v != null && !v.isNaN()) return v
            }
            if (now >= end) return null
            try {
                Thread.sleep(DEFROST_STATE_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
    }

    private fun fmtNum(d: Double): String =
        if (d == Math.floor(d) && Math.abs(d) < 1e12) d.toLong().toString() else d.toString()

    private fun notify(text: String): Boolean = runCatching {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "EvoDeck сценарии", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val n = if (Build.VERSION.SDK_INT >= 26) {
            android.app.Notification.Builder(ctx, CHANNEL)
                .setContentTitle("EvoDeck")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        } else {
            @Suppress("DEPRECATION")
            android.app.Notification.Builder(ctx)
                .setContentTitle("EvoDeck")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build()
        }
        nm.notify(text.hashCode(), n)
        true
    }.getOrDefault(false)

    private fun media(cmd: MediaCommand): Boolean = runCatching {
        val am = ctx.getSystemService(AudioManager::class.java)
        val key = mediaKeyCode(cmd)
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        if (cmd == MediaCommand.PLAY) {
            // Одна кнопка PLAY после холодного старта не будит Яндекс Музыку без сессии:
            // дополнительно запускаем цепочку MediaStarter (все её шаги — PLAY, не toggle).
            com.evolute.evodeck.core.MediaMonitor.startPlayback(ctx)
        }
        true
    }.getOrDefault(false)

    companion object {
        private const val CHANNEL = "evodeck_scenarios"

        /** Пауза между запусками приложений одного шага. */
        private const val INTER_LAUNCH_MS = 400L

        /** Сколько ждать свежий статус обдува стекла (поток EvoCar мог только стартовать). */
        private const val DEFROST_STATE_WAIT_MS = 1_500L
        private const val DEFROST_STATE_POLL_MS = 100L

        /**
         * Дискретная медиа-кнопка: PAUSE не должна превращаться в PLAY_PAUSE/toggle
         * (иначе на паузе включится музыка), PLAY — тоже не toggle. Toggle оставляем
         * только для явного [MediaCommand.PLAY_PAUSE].
         */
        internal fun mediaKeyCode(cmd: MediaCommand): Int = when (cmd) {
            MediaCommand.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            MediaCommand.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MediaCommand.PLAY_PAUSE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            MediaCommand.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MediaCommand.PREV -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            MediaCommand.STOP -> KeyEvent.KEYCODE_MEDIA_STOP
        }
    }
}
