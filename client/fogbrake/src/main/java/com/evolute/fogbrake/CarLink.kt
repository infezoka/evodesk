package com.evolute.fogbrake

import android.content.Context
import com.evolute.fogbrake.engine.BridgeEvent
import dadb.AdbShellStream
import java.io.File

data class Sample(
    val ts: Long,
    val speedKmh: Double?,
    val powerKw: Double?,
    val currentA: Double?,
    val socPct: Double?,
    val brake: Boolean?,
    val pedalValid: Boolean?,
    val lowBeam: Boolean?,
    val autoLight: Boolean?,
    val autoLowBeam: Boolean?,
    val fogLamp: Boolean?,
    val fogSwitch: Boolean?,
    val engineRpm: Double?,
    val voltageV: Double?,
    /** Мощность привода `0x21600142`, кВт (отрицательная — рекуперация). */
    val driveKw: Double? = null
)

/**
 * Постоянный мост: `EvoCar serve` для быстрой записи и `EvoCar watchhz`
 * для чтения сигналов. Работает через локальный root-ADB (127.0.0.1:5555).
 */
class CarLink(
    private val ctx: Context,
    private val onSample: (Sample) -> Unit,
    private val onEvent: (String) -> Unit,
    private val onFault: (String) -> Unit
) {
    private val adb = Adb(ctx)
    private var serve: AdbShellStream? = null
    private var watch: AdbShellStream? = null
    private var heartbeat: Thread? = null
    /** Все записи в сокет — по порядку на отдельном потоке, никогда на потоке вызывающего. */
    private val writer = SerialWriter("fogbrake-write")
    private val queryLock = Any()
    private val querySerial = java.util.concurrent.locks.ReentrantLock()
    private var pendingValue: String? = null
    private var pendingId: String? = null
    private var valueLatch: java.util.concurrent.CountDownLatch? = null

    @Volatile
    var ready = false
        private set

    @Volatile
    private var watchAlive = false

    /** Мост считаем здоровым, только когда живы и запись, и поток чтения. */
    val healthy: Boolean get() = ready && watchAlive

    @Volatile
    private var stopping = false

    @Synchronized
    fun start() {
        stopping = false
        watchAlive = false
        Thread({
            var attempt = 0
            while (!stopping && attempt < 3) {
                attempt++
                try {
                    if (attempt > 1) Thread.sleep(if (attempt == 2) 1_000L else 2_000L)
                    if (stopping) return@Thread
                    adb.connect()
                    if (stopping) {
                        runCatching { adb.close() }
                        return@Thread
                    }
                    ensureDex()
                    if (stopping) {
                        runCatching { adb.close() }
                        return@Thread
                    }
                    val s = adb.openShell("CLASSPATH=$DEX app_process /system/bin EvoCar serve")
                    if (stopping) {
                        runCatching { s.close() }
                        runCatching { adb.close() }
                        return@Thread
                    }
                    serve = s
                    Thread({ readServe(s) }, "fogbrake-serve").apply { isDaemon = true; start() }
                    // Первый холодный старт (ключ, dex, app_process) может занять больше 6 с.
                    val deadline = System.currentTimeMillis() + 20_000
                    while (!ready && !stopping && System.currentTimeMillis() < deadline) {
                        Thread.sleep(50)
                    }
                    if (stopping) return@Thread
                    if (!ready) throw IllegalStateException("EvoCar serve не ответил за 20 с")
                    val w = adb.openShell(
                        "CLASSPATH=$DEX app_process /system/bin EvoCar watchhz 86400 200 $WATCH_IDS"
                    )
                    if (stopping) {
                        runCatching { w.close() }
                        runCatching { adb.close() }
                        return@Thread
                    }
                    watch = w
                    watchAlive = true
                    Thread({ readWatch(w) }, "fogbrake-watch").apply { isDaemon = true; start() }
                    heartbeat = Thread({
                        while (!stopping) {
                            try {
                                Thread.sleep(10_000)
                            } catch (e: InterruptedException) {
                                return@Thread
                            }
                            if (ready) ping()
                        }
                    }, "fogbrake-heartbeat").apply {
                        isDaemon = true
                        start()
                    }
                    return@Thread
                } catch (e: InterruptedException) {
                    return@Thread
                } catch (t: Throwable) {
                    if (stopping) return@Thread
                    onFault("ADB (попытка $attempt): ${t.message ?: t.javaClass.simpleName}")
                    runCatching { serve?.close() }
                    serve = null
                    ready = false
                    runCatching { watch?.close() }
                    watch = null
                    watchAlive = false
                    runCatching { adb.close() }
                }
            }
            if (!stopping) onFault("Не удалось подключиться к ADB после 3 попыток")
        }, "fogbrake-connect").apply { isDaemon = true; start() }
    }

    /** Прогрев: сгенерировать ключ, подключиться к ADB и положить evo.dex. */
    fun prepareOnly() {
        adb.connect()
        ensureDex()
    }

    fun set(on: Boolean) {
        val st = serve ?: return
        if (!ready) return
        writer.post {
            runCatching { st.write("set $FOG_ID 0 int ${if (on) 1 else 2}\n") }
                .onFailure { if (!stopping) onFault("Запись: ${it.message ?: it.javaClass.simpleName}") }
        }
    }

    /**
     * Принудительный режим света (IVI_BEAMLIGHTMODESET):
     * 1 = OFF, 2 = ближний, 3 = AUTO. Нужен, чтобы BCM принял задние ПТФ.
     */
    fun setBeamMode(mode: Int) {
        val st = serve ?: return
        if (!ready) return
        writer.post {
            runCatching { st.write("set $BEAM_MODE_ID 0 int $mode\n") }
                .onFailure { if (!stopping) onFault("Свет: ${it.message ?: it.javaClass.simpleName}") }
        }
    }

    fun ping() {
        val st = serve ?: return
        if (!ready) return
        writer.post { runCatching { st.write("ping\n") } }
    }

    /** Разовое чтение CarProperty через serve. null — нет ответа/не число. */
    fun query(id: String, timeoutMs: Long = 900L): Double? {
        val st = serve ?: return null
        if (!ready) return null
        querySerial.lock()
        try {
            val latch = java.util.concurrent.CountDownLatch(1)
            synchronized(queryLock) {
                pendingId = id.lowercase()
                pendingValue = null
                valueLatch = latch
            }
            if (writer.post { runCatching { st.write("get $id\n") } }) {
                runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
            }
            val raw = synchronized(queryLock) {
                valueLatch = null
                pendingId = null
                pendingValue
            }
            return parseValue(raw)
        } finally {
            querySerial.unlock()
        }
    }

    private fun parseValue(raw: String?): Double? = when (raw?.lowercase()) {
        "true" -> 1.0
        "false" -> 0.0
        else -> raw?.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    @Synchronized
    fun stop() {
        stopping = true
        watchAlive = false
        ready = false
        val s = serve
        val w = watch
        // quit и закрытие — в той же очереди, после уже поставленных OFF/возврата света.
        writer.close {
            if (s != null) runCatching { s.write("quit\n") }
            runCatching { s?.close() }
            runCatching { w?.close() }
            runCatching { adb.close() }
        }
    }

    private fun readServe(st: AdbShellStream) {
        val buf = StringBuilder()
        try {
            while (true) {
                val p = st.read()
                if (p.id == 3) break
                buf.append(String(p.payload, Charsets.UTF_8))
                while (true) {
                    val i = buf.indexOf("\n")
                    if (i < 0) break
                    val line = buf.substring(0, i).trim()
                    buf.delete(0, i + 1)
                    if (line.isEmpty()) continue
                    if (line.startsWith("EVOCAR_READY")) ready = true
                    if (line.startsWith("EVOCAR_VALUE")) {
                        val rid = Regex("id=(0x[0-9a-fA-F]+)").find(line)
                            ?.groupValues?.get(1)?.lowercase()
                        val raw = Regex("value=(\\S+)").find(line)?.groupValues?.get(1)
                        synchronized(queryLock) {
                            if (valueLatch != null && rid != null && rid == pendingId) {
                                pendingValue = raw
                                valueLatch?.countDown()
                            }
                        }
                    }
                    // Только ошибка команды; EVOCAR_FAILSAFE* — событие watchdog, не ответ на get.
                    if (BridgeEvent.parse(line, FOG_ID) == BridgeEvent.Fail) {
                        synchronized(queryLock) {
                            pendingValue = null
                            valueLatch?.countDown()
                        }
                    }
                    onEvent(line)
                }
            }
        } catch (t: Throwable) {
            if (!stopping) onFault("Чтение serve: ${t.message}")
        } finally {
            ready = false
            if (!stopping) onFault("EvoCar serve завершился")
        }
    }

    private fun readWatch(st: AdbShellStream) {
        val buf = StringBuilder()
        try {
            while (true) {
                val p = st.read()
                if (p.id == 3) break
                buf.append(String(p.payload, Charsets.UTF_8))
                while (true) {
                    val i = buf.indexOf("\n")
                    if (i < 0) break
                    val line = buf.substring(0, i).trim()
                    buf.delete(0, i + 1)
                    // После stop() кадры из буфера уже не нужны: контроллер сменился или спит.
                    if (stopping) return
                    if (line.startsWith("EVOCAR_T")) parse(line)?.let(onSample)
                }
            }
        } catch (t: Throwable) {
            if (!stopping) onFault("Чтение watch: ${t.message}")
        } finally {
            watchAlive = false
            if (!stopping) onFault("EvoCar watch завершился")
        }
    }

    private fun parse(line: String): Sample? {
        val ts = Regex("t=(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val v = HashMap<String, String>()
        Regex("(0x[0-9a-fA-F]+)=([^\\s]+)").findAll(line).forEach { m ->
            v[m.groupValues[1].lowercase()] = m.groupValues[2]
        }
        fun d(key: String): Double? = v[key]?.toDoubleOrNull()?.takeIf { it.isFinite() }
        fun b(key: String): Boolean? = v[key]?.let { raw ->
            when (raw.lowercase()) {
                "true" -> true
                "false" -> false
                else -> raw.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { it != 0.0 }
            }
        }
        return Sample(
            ts = ts,
            speedKmh = d(SPEED_ID)?.takeIf { it in 0.0..400.0 },
            powerKw = d(POWER_ID)?.takeIf { it in -1000.0..1000.0 },
            currentA = d(CURRENT_ID)?.takeIf { it in -1000.0..1000.0 },
            socPct = d(SOC_ID)?.takeIf { it in 0.0..100.0 },
            brake = b(BRAKE_ID),
            pedalValid = v[BRAKE_VALID_ID]?.toDoubleOrNull()?.let { it == 0.0 },
            lowBeam = b(LOW_BEAM_ID) ?: b(LOW_BEAM_LAMP_ID),
            autoLight = b(AUTO_LIGHT_ID),
            // AUTO mode is not the same as "low beam is actually on": at
            // daylight the BCM keeps the lamps off and ignores rear fog.
            autoLowBeam = b(AUTO_LOW_BEAM_ID),
            fogLamp = b(FOG_STATUS_ID) ?: b(FOG_LAMP_ID),
            fogSwitch = b(FOG_SWITCH_ID),
            engineRpm = d(ENGINE_RPM_ID),
            voltageV = d(VOLTAGE_ID),
            driveKw = d(DRIVE_POWER_ID)
        )
    }

    private fun ensureDex() {
        adb.shell("mkdir -p $DIR")
        val local = File(ctx.cacheDir, "evo.dex")
        ctx.assets.open("evo.dex").use { input ->
            local.outputStream().use { output -> input.copyTo(output) }
        }
        val hash = sha256(local)
        val marker = "$hash-${BuildConfig.VERSION_CODE}"
        fun remoteHash(): String =
            adb.shell("sha256sum $DEX 2>/dev/null").output.trim().substringBefore(' ').trim()
        val current = adb.shell("cat $MARKER 2>/dev/null").output.trim()
        if (current == marker && (remoteHash().isEmpty() || remoteHash() == hash)) return
        if (!adb.push(local, DEX, 0b110100100)) {
            throw IllegalStateException("не удалось отправить evo.dex на устройство")
        }
        adb.shell("chmod 644 $DEX")
        val actual = remoteHash()
        if (actual.isNotEmpty() && actual != hash) {
            throw IllegalStateException("хэш evo.dex на устройстве не совпал")
        }
        adb.shell("echo '$marker' > $MARKER")
    }

    private fun sha256(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val DIR = "/data/local/tmp/fogbrake"
        const val DEX = "$DIR/evo.dex"
        private const val MARKER = "$DIR/evo.dex.version"
        const val FOG_ID = "0x214002e1"
        /** Режим света: 1 = OFF, 2 = ближний, 3 = AUTO, 0 = нет запроса. */
        const val BEAM_MODE_ID = "0x214002df"
        const val SPEED_ID = "0x214028c2"
        const val POWER_ID = "0x21600101"
        const val CURRENT_ID = "0x21600123"
        const val SOC_ID = "0x21600102"
        const val BRAKE_ID = "0x21400143"
        const val BRAKE_VALID_ID = "0x21400144"
        const val FOG_LAMP_ID = "0x21402842"
        const val FOG_STATUS_ID = "0x21400440"
        const val FOG_SWITCH_ID = "0x21400529"
        const val ENGINE_RPM_ID = "0x2140016c"
        const val VOLTAGE_ID = "0x21600100"
        /** Мощность привода, кВт; при зарядке генератором 0, при рекуперации отрицательная. */
        const val DRIVE_POWER_ID = "0x21600142"
        const val LOW_BEAM_ID = "0x2140043c"
        const val LOW_BEAM_LAMP_ID = "0x2140283f"
        const val AUTO_LIGHT_ID = "0x21400462"
        const val AUTO_LOW_BEAM_ID = "0x21400446"

        val WATCH_IDS = listOf(
            SPEED_ID, POWER_ID, CURRENT_ID, SOC_ID,
            BRAKE_ID, BRAKE_VALID_ID, FOG_LAMP_ID, FOG_STATUS_ID, FOG_SWITCH_ID,
            LOW_BEAM_ID, LOW_BEAM_LAMP_ID, AUTO_LIGHT_ID, AUTO_LOW_BEAM_ID,
            ENGINE_RPM_ID, VOLTAGE_ID, DRIVE_POWER_ID
        ).joinToString(" ")
    }
}
