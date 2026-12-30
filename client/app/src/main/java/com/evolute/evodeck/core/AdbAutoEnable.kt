package com.evolute.evodeck.core

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.locks.ReentrantLock

/**
 * Автовключение ADB после перезагрузки без root-ADB.
 *
 * Проверено на F515 20.12.2026: вендорский `CoreSystemApplication` при загрузке пишет
 * `adb_enabled : 0` (в `settings_global.xml`), поэтому adbd не стартует, пока
 * пользователь не переключит «Отладка по USB». Тумблер в Настройках просто пишет
 * `Settings.Global.ADB_ENABLED`; system_server (`AdbService`/`AdbSettingsObserver`)
 * по смене значения запускает adbd. EvoDeck с разрешением `WRITE_SECURE_SETTINGS`
 * (выдаётся `pm grant` по root-ADB, см. SelfGrant) делает то же самое на старте.
 *
 * С 1.80 ([bringUp]): решение «писать или нет» принимает [AdbAutoEnablePolicy] по
 * текущему значению и по тому, слушает ли adbd TCP 5555 (простой connect сокета, без
 * ключа ADB — работает и в direct boot). Живой adbd при `adb_enabled=1` НЕ дёргается:
 * переключение 1→0 останавливает adbd и рвёт чужие сессии.
 */
object AdbAutoEnable {

    private val bringUpLock = ReentrantLock()

    fun canWrite(ctx: Context): Boolean = runCatching {
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Текущее `adb_enabled`; null — не прочитано. */
    fun read(ctx: Context): Int? = runCatching {
        Settings.Global.getInt(ctx.applicationContext.contentResolver, Settings.Global.ADB_ENABLED)
    }.getOrNull()

    /**
     * Записать adb_enabled 0→1 (как переключатель «Отладка по USB»). Вызывать, только
     * когда adbd не отвечает: при живом adbd 1→0 его остановит.
     */
    fun enable(ctx: Context): String {
        if (!canWrite(ctx)) return "нет WRITE_SECURE_SETTINGS"
        val cur = read(ctx)
        // Всегда 0→1: AdbService реагирует на смену значения, а при 1→1 уведомления нет
        // (вендор мог сбросить настройку в 0 только в начале загрузки).
        toggle(ctx)
        return "adb_enabled ${cur ?: "?"}→0→1 (Settings.Global)"
    }

    private fun write(ctx: Context, value: Int) {
        runCatching {
            Settings.Global.putInt(ctx.applicationContext.contentResolver, Settings.Global.ADB_ENABLED, value)
        }
    }

    private fun toggle(ctx: Context) {
        write(ctx, 0)
        runCatching { Thread.sleep(AdbAutoEnablePolicy.TOGGLE_GAP_MS) }
        write(ctx, 1)
    }

    /** adbd принимает TCP на [Adb.HOST]:[Adb.PORT] (только connect, без протокола ADB). */
    fun tcpListening(timeoutMs: Int = 400): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(Adb.HOST, Adb.PORT), timeoutMs) }
        true
    }.getOrDefault(false)

    /**
     * Ранний подъём adbd на TCP 5555 с ограниченными повторами (ранний boot-receiver,
     * обновление APK, догоняющие проверки). Только Settings.Global + connect сокета:
     * без shell, без ключа ADB, без DoIP. Ничего не бросает.
     */
    fun bringUp(ctx: Context, tag: String, deadline: Deadline): AdbAutoEnablePolicy.Outcome {
        if (!bringUpLock.tryLock()) {
            bringUpLock.lock()
            bringUpLock.unlock()
            val up = tcpListening()
            val res = AdbAutoEnablePolicy.Outcome(read(ctx), up, emptyList(), up, canWrite(ctx))
            Journal.line("adb[$tag]: сериализация — ${res.describe()}")
            return res
        }
        try {
            val writable = canWrite(ctx)
            val res = AdbAutoEnablePolicy.run(
                deadline = deadline,
                canWrite = writable,
                read = { read(ctx) },
                listening = { tcpListening() },
                write = { action ->
                    when (action) {
                        AdbAutoEnablePolicy.Action.WRITE_ONE -> write(ctx, 1)
                        AdbAutoEnablePolicy.Action.TOGGLE -> toggle(ctx)
                        AdbAutoEnablePolicy.Action.NONE -> Unit
                    }
                }
            )
            Journal.line("adb[$tag]: ${res.describe()}")
            return res
        } finally {
            bringUpLock.unlock()
        }
    }
}

/**
 * Чистая логика раннего подъёма ADB (без Android — покрыто unit-тестами).
 *
 * Решение по (adb_enabled, TCP 5555):
 * - слушает и `1` → ничего (не трогаем чужие сессии);
 * - слушает, но не `1` → дописать `1` без переключения (adbd уже жив, вендор мог
 *   сбросить значение — следующий ребут/наблюдатель иначе его остановит);
 * - не слушает и `0` → записать `1` (смена 0→1 запускает adbd);
 * - не слушает и `1`/неизвестно → переключить 0→1 (при 1→1 AdbService не уведомляется).
 *
 * Повторы: не больше [MAX_TRIES] записей, после каждой ждём TCP до [WAIT_MS] с опросом
 * раз в [POLL_MS]; всё в пределах общего [Deadline].
 */
object AdbAutoEnablePolicy {

    enum class Action { NONE, WRITE_ONE, TOGGLE }

    const val MAX_TRIES = 3
    const val WAIT_MS = 4_000L
    const val POLL_MS = 500L
    const val TOGGLE_GAP_MS = 400L

    /** Бюджет раннего receiver: держим упорядоченный BOOT_COMPLETED недолго. */
    const val EARLY_BUDGET_MS = 20_000L

    /** Из него на `root:` (перезапуск adbd) — остаток, но не больше. */
    const val ROOT_BUDGET_MS = 9_000L

    /**
     * Догоняющие проверки после загрузки (мс от старта receiver): вендор может сбросить
     * `adb_enabled` позже нас. Только connect сокета; подъём — лишь если порт закрыт.
     */
    val FOLLOW_UP_MS = longArrayOf(15_000L, 45_000L, 120_000L)

    fun decide(current: Int?, listening: Boolean): Action = when {
        listening && current == 1 -> Action.NONE
        listening -> if (current == 0) Action.WRITE_ONE else Action.NONE
        current == 0 -> Action.WRITE_ONE
        else -> Action.TOGGLE
    }

    data class Outcome(
        val before: Int?,
        val listeningBefore: Boolean,
        val writes: List<Action>,
        val up: Boolean,
        val canWrite: Boolean
    ) {
        fun describe(): String {
            val b = "adb_enabled=${before ?: "?"}, tcp:5555 ${if (listeningBefore) "слушает" else "закрыт"}"
            return when {
                writes.isEmpty() && up -> "$b — ADB уже поднят, не трогаем"
                !canWrite && !up -> "$b — нет WRITE_SECURE_SETTINGS, сам EvoDeck ADB не включит; дальше DoIP, " +
                    "а если и он не ответит — включить «Отладка по USB» в настройках ГУ и открыть EvoDeck"
                up -> "$b — записи ${writes.joinToString(",")}; adbd слушает 5555"
                else -> "$b — записи ${writes.joinToString(",").ifEmpty { "-" }}; adbd НЕ поднялся " +
                    "(persist.adb.tcp.port не задан? вендор снова сбросил adb_enabled?)"
            }
        }
    }

    fun run(
        deadline: Deadline,
        canWrite: Boolean,
        read: () -> Int?,
        listening: () -> Boolean,
        write: (Action) -> Unit
    ): Outcome {
        val before = read()
        val listen0 = listening()
        val writes = ArrayList<Action>()
        var up = listen0
        var cur = before
        var tcp = listen0
        while (canWrite && writes.size < MAX_TRIES && !deadline.expired) {
            val action = decide(cur, tcp)
            if (action == Action.NONE) break
            write(action)
            writes += action
            if (tcp) {
                // adbd уже слушал — только дописали значение, ждать нечего.
                up = true
                break
            }
            val wait = deadline.within(WAIT_MS)
            up = wait.retry(POLL_MS) { if (listening()) true else null } == true
            if (up) break
            cur = read()
            tcp = false
        }
        return Outcome(before, listen0, writes, up, canWrite)
    }

    /** Нужна ли догоняющая попытка подъёма: только если порт закрыт и писать можем. */
    fun followUpNeeded(listening: Boolean, canWrite: Boolean): Boolean = !listening && canWrite
}
