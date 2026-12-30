package com.evolute.evodeck.core.wheel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Приёмник кнопок руля. Агент `evo-keys.js` в
 * `com.core.system.service` подключается к abstract-сокету `evodeck_keys_v1` и
 * присылает строки `GESTURE <keyCode> <SINGLE|LONG> <eventTime> <seq>`.
 *
 * Здесь:
 * 1. сокет читается в отдельном потоке, разбор — сразу, выполнение — на main;
 * 2. [WheelGestureDetector] собирает DOUBLE из двух SINGLE (окно 350 мс; ждёт только если
 *    на DOUBLE кнопки что-то назначено). Агент открывает новое соединение на каждое
 *    нажатие, поэтому разрыв соединения детектор не сбрасывает (см. [WheelProtocol]);
 * 3. назначение берётся из [WheelMappingStore] на каждое событие — правки в UI
 *    применяются без перезапуска сервиса;
 * 4. действие выполняет [WheelExecutor], в [WheelLog] пишется событие и
 *    результат.
 */
class WheelKeyService : Service() {

    @Volatile private var running = false
    private var worker: Thread? = null
    private var server: LocalServerSocket? = null

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Ждём второго нажатия, только если на DOUBLE этой кнопки что-то назначено: иначе
     * одиночное выполняется без задержки 350 мс.
     */
    private val detector = WheelGestureDetector(waitsForDouble = { code ->
        runCatching { !WheelMappingStore(this).load().binding(code, WheelGesture.DOUBLE).isNone }
            .getOrDefault(true)
    })
    private lateinit var executor: WheelExecutor

    /** Для последнего нажатия 231: Sera промолчала. Только main. */
    private var seraSilent = false

    /**
     * Таймер окна двойного нажатия: подтверждает одиночное. Handler (uptime) мог сработать
     * раньше часов детектора — тогда tick() пуст, и без повтора одиночное висело бы в буфере
     * и выполнялось только при следующем нажатии.
     */
    private val windowTick: Runnable = object : Runnable {
        override fun run() {
            fire(detector.tick())
            detector.dueInMs()?.let { main.postDelayed(this, it.coerceAtLeast(1L)) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val ok = runCatching {
            startForeground(NOTIF_ID, notification("Ожидание кнопок руля"))
            true
        }.getOrDefault(false)
        if (!ok) {
            WheelStatus.lastError = "startForeground отклонён"
            WheelLog.add("сервис: startForeground отклонён, остановлен")
            stopSelf()
            return
        }
        executor = WheelExecutor(this, scope)
        running = true
        WheelStatus.serviceRunning = true
        WheelStatus.startedAt = System.currentTimeMillis()
        WheelStatus.lastError = ""
        worker = Thread({ loop() }, "evodeck-wheel").apply {
            isDaemon = true
            start()
        }
        registerGestureReceiver()
        runCatching { WheelMappingStore(this).seedVoice() }
        // На загрузке сервис встаёт раньше root ADB, а BootReceiver тогда пропускает тумблеры:
        // guard ждёт ADB до 2 минут, пишет список кнопок и ставит агента, если его нет.
        WheelAgentSync.guard(this, "старт сервиса", force = true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        if (receiverRegistered) {
            runCatching { unregisterReceiver(gestureReceiver) }
            receiverRegistered = false
        }
        WheelStatus.serviceRunning = false
        WheelStatus.listening = false
        main.removeCallbacksAndMessages(null)
        detector.reset()
        // close() у LocalServerSocket не всегда будит accept(): будим пустым подключением,
        // иначе поток держит имя сокета и новый экземпляр сервиса не сможет его занять.
        if (server != null) wakeAccept()
        runCatching { server?.close() }
        server = null
        worker?.interrupt()
        worker = null
        scope.cancel()
        super.onDestroy()
    }

    private fun loop() {
        var lastError = ""
        while (running) {
            try {
                val srv = LocalServerSocket(SOCKET)
                server = srv
                WheelStatus.listening = true
                lastError = ""
                updateNotification("Кнопки руля: жду нажатий")
                WheelLog.add("сервис: слушаю $SOCKET")
                while (running) {
                    val client = srv.accept()
                    if (!running) {
                        runCatching { client.close() }
                        break
                    }
                    WheelStatus.connections++
                    // Агент шлёт одну строку и закрывает соединение: таймаут защищает поток
                    // от «повисшего» клиента.
                    runCatching { client.soTimeout = CLIENT_TIMEOUT_MS }
                    try {
                        BufferedReader(InputStreamReader(client.inputStream)).use { reader ->
                            while (running) {
                                val line = reader.readLine() ?: break
                                handle(line)
                            }
                        }
                    } catch (t: Throwable) {
                        // Ошибка одного клиента не должна ронять сервер-сокет.
                        WheelStatus.lastError = "клиент: ${t.message ?: t.javaClass.simpleName}"
                    } finally {
                        runCatching { client.close() }
                    }
                    // Разрыв соединения детектор НЕ сбрасывает: агент открывает новое соединение
                    // на каждое нажатие, и сброс здесь стирал бы одиночное из окна двойного —
                    // одиночные и двойные не выполнялись бы никогда (работало бы только долгое).
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                WheelStatus.listening = false
                if (running) WheelStatus.lastError = "сокет: $msg"
                if (msg != lastError && running) {
                    lastError = msg
                    WheelLog.add("сервис: сокет ($msg), повтор через ${RETRY_MS / 1000} с")
                    updateNotification("Ожидание кнопок руля")
                }
            } finally {
                WheelStatus.listening = false
                runCatching { server?.close() }
                server = null
            }
            if (!running) break
            try {
                Thread.sleep(RETRY_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private var receiverRegistered = false

    /** Строки агента broadcast'ом (запасной канал, см. [ACTION_GESTURE]). onReceive — на main. */
    private val gestureReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!running || intent.action != ACTION_GESTURE) return
            val line = intent.getStringExtra(EXTRA_LINE) ?: return
            WheelStatus.broadcasts++
            handle(line)
        }
    }

    private fun registerGestureReceiver() {
        val filter = IntentFilter(ACTION_GESTURE)
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(gestureReceiver, filter, SENDER_PERMISSION, null, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(gestureReceiver, filter, SENDER_PERMISSION, null)
            }
            true
        }.getOrElse {
            WheelLog.add("сервис: broadcast-приёмник не зарегистрирован (${it.message ?: it.javaClass.simpleName})")
            false
        }
        receiverRegistered = ok
        if (ok) WheelLog.add("сервис: принимаю и broadcast $ACTION_GESTURE")
    }

    /** Поток сокета: только разбор строки, никакой работы с UI. */
    private fun handle(line: String) {
        val parsed = WheelProtocol.parse(line)
        if (parsed == null) {
            if (line.isNotBlank()) WheelStatus.lastError = "непонятная строка: ${line.take(60)}"
            return
        }
        WheelStatus.lastLine = line.trim().take(80)
        WheelStatus.lastLineAt = System.currentTimeMillis()
        when (parsed) {
            is WheelProtocol.Line.Ping -> {
                WheelStatus.lastPingAt = WheelStatus.lastLineAt
                WheelLog.add("проверка сокета: ок ${parsed.tag}".trim())
            }
            is WheelProtocol.Line.Voice -> {
                WheelStatus.voiceState = parsed.state
                WheelLog.add(voiceText(parsed.state))
            }
            is WheelProtocol.Line.Gesture -> {
                // Агент DOUBLE не присылает: двойное собирает детектор на стороне EvoDeck.
                if (parsed.gesture == WheelGesture.DOUBLE) return
                WheelStatus.gestures++
                main.post {
                    if (parsed.keyCode == KEY_VOICE) seraSilent = parsed.captured
                    onGesture(parsed.keyCode, parsed.gesture)
                }
            }
        }
    }

    private fun wakeAccept() {
        runCatching {
            LocalSocket().use {
                it.connect(LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.ABSTRACT))
            }
        }
    }

    private fun onGesture(keyCode: Int, gesture: WheelGesture) {
        main.removeCallbacks(windowTick)
        val fired = detector.onGesture(keyCode, gesture)
        if (gesture == WheelGesture.SINGLE && fired.isEmpty()) {
            WheelLog.add("${WheelKeys.title(keyCode)} ($keyCode): одно, жду ${detector.windowMs} мс")
        }
        fire(fired)
        if (detector.hasPending) main.postDelayed(windowTick, detector.windowMs)
    }

    private fun fire(events: List<WheelGestureDetector.Fired>) {
        if (events.isEmpty()) return
        main.removeCallbacks(windowTick)
        for (event in events) execute(event)
    }

    private fun execute(event: WheelGestureDetector.Fired) {
        val binding = runCatching { WheelMappingStore(this).load().binding(event.keyCode, event.gesture) }
            .getOrDefault(WheelBinding.EMPTY)
        val label = WheelLabels.describe(this, binding)
        val outcome = runCatching { executor.perform(binding, event.keyCode, seraSilent) }
            .getOrElse { WheelExecutor.Outcome(false, it.message ?: it.javaClass.simpleName) }
        val result = when {
            outcome.ok && binding.action in SHOW_DETAIL -> "→ $label: ${outcome.detail}"
            outcome.ok -> "→ $label"
            binding.action == WheelAction.NONE -> "→ не назначено"
            else -> "→ $label: ${outcome.detail}"
        }
        WheelLog.add("${WheelKeys.title(event.keyCode)} (${event.keyCode}) ${event.gesture.title} $result")
        updateNotification("${WheelKeys.title(event.keyCode)}: $label")
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "EvoDeck кнопки руля", NotificationManager.IMPORTANCE_LOW)
            )
        }
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
                .setContentTitle("EvoDeck: кнопки руля")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("EvoDeck: кнопки руля")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_directions)
                .setOngoing(true)
                .build()
        }
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification(text))
        }
    }

    companion object {
        /** Действия, у которых «выполнено» мало: важно, что именно запустилось. */
        private val SHOW_DETAIL = setOf(WheelAction.VOICE, WheelAction.ASSISTANT, WheelAction.MUSIC_SEARCH)

        private const val CHANNEL = "evodeck_wheel"
        private const val NOTIF_ID = 4182
        private const val SOCKET = WheelProtocol.SOCKET
        private const val RETRY_MS = 2_000L
        private const val CLIENT_TIMEOUT_MS = 2_000

        /**
         * Запасной канал агента: под Enforcing `connectto` system_app -> untrusted_app в сокет
         * запрещён (avc denied), и агент шлёт ту же строку broadcast'ом (binder разрешён).
         * Отправитель — uid system (`com.core.system.service`): у него INJECT_EVENTS, у сторонних
         * приложений — нет, поэтому чужие «нажатия» сюда не пройдут.
         */
        const val ACTION_GESTURE = "com.evolute.evodeck.action.WHEEL_GESTURE"
        const val EXTRA_LINE = "line"
        const val SENDER_PERMISSION = "android.permission.INJECT_EVENTS"
        /** Токен в файле `active`: «EvoDeck принимает broadcast» (см. evo-keys.js). */
        const val BCAST_TOKEN = "bcast"

        /** Тумблер «Перехват кнопок руля» (prefs `features`, как у DashboardActivity). */
        fun enabledInPrefs(ctx: Context): Boolean =
            ctx.getSharedPreferences("features", Context.MODE_PRIVATE)
                .getBoolean("f_wheel_remap", false)

        /**
         * Поднять приёмник, если тумблер включён, а сервис не запущен (после force-stop
         * START_STICKY не срабатывает, и агент слал бы строки в пустоту).
         */
        fun ensure(ctx: Context) {
            if (!enabledInPrefs(ctx)) return
            // Агент мог пропасть (ребут при позднем ADB, перезапуск хоста) — дотянуть в фоне.
            WheelAgentSync.guard(ctx, "ensure")
            if (WheelStatus.serviceRunning) return
            runCatching { start(ctx) }
                .onFailure { WheelStatus.lastError = "запуск сервиса: ${it.message ?: it.javaClass.simpleName}" }
        }

        // Настройка «Куда голос с руля» живёт в WheelVoice; константы оставлены
        // здесь, потому что их использует DashboardActivity (историческое место).
        const val TARGET_SYSTEM = WheelVoice.TARGET_SYSTEM
        const val TARGET_NAVI = WheelVoice.TARGET_NAVI
        const val TARGET_ALICE = WheelVoice.TARGET_ALICE
        const val TARGET_BRIDGE = WheelVoice.TARGET_BRIDGE
        const val TARGET_CUSTOM = WheelVoice.TARGET_CUSTOM

        const val KEY_PLAY_PAUSE = WheelKeys.KEY_PLAY_PAUSE
        const val KEY_NEXT = WheelKeys.KEY_NEXT
        const val KEY_PREVIOUS = WheelKeys.KEY_PREVIOUS
        const val KEY_VOICE = WheelKeys.KEY_VOICE

        const val PKG_NAVI = WheelVoice.PKG_NAVI

        fun voiceTarget(ctx: Context): String = WheelVoice.target(ctx)

        fun setVoiceTarget(ctx: Context, target: String) {
            WheelVoice.setTarget(ctx, target)
            WheelLog.add("голос: получатель — $target")
            // Снять своё — и при выключенном тумблере: иначе после включения Sera осталась бы без кнопки.
            if (enabledInPrefs(ctx) || target == WheelVoice.TARGET_SYSTEM) runCatching { WheelMappingStore(ctx).targetChanged() }
            // От получателя зависит токен nosera.
            WheelAgentSync.syncAsync(ctx)
            voiceMuteFollows(ctx)
        }

        /** Выбранного штатного ассистента не глушим (docs/MUTE-VOICE.md). Итог — сообщением: команда идёт до 16 с. */
        private fun voiceMuteFollows(ctx: Context) {
            val app = ctx.applicationContext
            com.evolute.evodeck.core.MuteVoiceBridge.refreshAsync(app) { note ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    runCatching { android.widget.Toast.makeText(app, note.replaceFirstChar { it.uppercase() }, android.widget.Toast.LENGTH_LONG).show() }
                }
            }
        }

        /** Строка EvoKeys о Sera — словами. */
        internal fun voiceText(state: String): String = "голос 231: " + when {
            "sera=off" in state && "want=off" in state -> "Sera снята с кнопки"
            "sera=off" in state -> "EvoDeck больше не держит Sera снятой с кнопки. " + com.evolute.evodeck.core.assist.AssistantState.UNTIL_RESTART
            "sera=on" in state && "want=off" in state -> "Sera снять не удалось, она отвечает сама"
            "sera=on" in state -> "отвечает штатная Sera"
            "sera=absent" in state -> "Sera не запущена"
            else -> "состояние Sera не прочитать"
        } + " [$state]"

        fun voiceCustomPackage(ctx: Context): String = WheelVoice.customPackage(ctx)

        fun setVoiceCustomPackage(ctx: Context, pkg: String) = WheelVoice.setCustomPackage(ctx, pkg)

        fun start(ctx: Context) {
            val i = Intent(ctx, WheelKeyService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, WheelKeyService::class.java))
        }
    }
}
