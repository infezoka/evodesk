package com.evolute.evodeck.core

import android.content.Context
import android.os.Process
import android.os.SystemClock

/**
 * Закрепляет ADB, пока он жив: выдаёт EvoDeck `WRITE_SECURE_SETTINGS` и ставит `persist.adb.tcp.port`.
 *
 * Вендор на каждой загрузке пишет `adb_enabled=0`. Вернуть 1 без ADB можно только с этим правом
 * ([AdbAutoEnable]), а выдаёт его только ADB. Раньше право выдавал лишь `SelfGrant` — на загрузке и при
 * открытии «Настроек EvoDeck». После чистой установки пользователь открывал главный экран и перезагружал
 * ГУ: ADB был жив, но право никто не взял, и дальше поднять его было нечем. Теперь право берётся при
 * первой же живой сессии, кто бы её ни открыл.
 *
 * Только свой пакет, штатная `pm grant`; SELinux не меняется.
 */
object AdbPersist {
    const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"
    const val PORT = 5555

    /** Неудачу повторяем не чаще: `ensureAdb` зовут десятки мест. */
    const val RETRY_MS = 60_000L

    /** Без порта в persist-свойстве adbd после ребута поднимется, но TCP слушать не будет. */
    const val PORT_CMD = "[ \"\$(getprop persist.adb.tcp.port)\" = $PORT ] || setprop persist.adb.tcp.port $PORT; " +
        "echo \"port=\$(getprop persist.adb.tcp.port)\""

    fun grantCommand(pkg: String, user: Int): String = BinderCmd.line("pm grant --user $user $pkg $PERMISSION")

    fun portReady(output: String): Boolean = Regex("(?m)^port=$PORT\\s*$").containsMatchIn(output)

    /** Есть ли что делать и пора ли. [lastTryAt] = 0 — ещё не пробовали. */
    fun due(granted: Boolean, portReady: Boolean, lastTryAt: Long, now: Long): Boolean =
        !(granted && portReady) && (lastTryAt == 0L || now - lastTryAt >= RETRY_MS)

    @Volatile private var portDone = false
    private var lastTryAt = 0L

    @Synchronized
    private fun claim(granted: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!due(granted, portDone, lastTryAt, now)) return false
        lastTryAt = now
        return true
    }

    private val noted = HashMap<String, String>()

    /** Один и тот же отказ — в журнал один раз: повтор идёт раз в минуту, пока ADB жив. */
    @Synchronized
    internal fun news(key: String, text: String): Boolean = noted.put(key, text) != text

    private fun note(key: String, text: String) {
        if (news(key, text)) Journal.line(text)
    }

    private var lastCatchUpAt = 0L

    /** Порт закрыт — попытку не тратим: «Отладку по USB» могут включить в любую секунду. */
    fun catchUpDue(granted: Boolean, listening: Boolean, lastTryAt: Long, now: Long): Boolean =
        listening && due(granted, granted, lastTryAt, now)

    /**
     * ADB мог ожить без нас (тумблер в настройках ГУ, обновление APK): права нет, а порт слушает — берём право сразу,
     * короткой сессией, без DoIP. Не чаще [RETRY_MS]: иначе отказ в вопросе «Разрешить отладку» тут же вызывал бы новый.
     */
    fun catchUp(ctx: Context, tag: String) {
        val app = ctx.applicationContext
        if (AdbAutoEnable.canWrite(app)) return
        val listening = AdbAutoEnable.tcpListening()
        synchronized(this) {
            val now = SystemClock.elapsedRealtime()
            if (!catchUpDue(false, listening, lastCatchUpAt, now)) return
            lastCatchUpAt = now
        }
        val adb = Adb(app, socketTimeout = 10_000, connectTimeout = 2_000)
        try {
            adb.connect()
            val why = adb.ping()
            if (why == null) ensure(app, adb) else note("catch-up", "adb[$tag]: порт 5555 слушает, но shell не ответил ($why)")
        } catch (t: Throwable) {
            note("catch-up", "adb[$tag]: закрепить не вышло — ${t.message ?: t.javaClass.simpleName}")
        } finally {
            adb.close()
        }
    }

    /** Ничего не бросает. [adb] — живая сессия; не с главного потока. */
    fun ensure(ctx: Context, adb: Adb) {
        val app = ctx.applicationContext
        val had = AdbAutoEnable.canWrite(app)
        if (!claim(had)) return
        runCatching {
            if (!had) {
                val r = adb.shell(grantCommand(app.packageName, Process.myUid() / 100_000))
                // Верим не коду возврата, а системе: право уже видно этому процессу.
                note(
                    "grant",
                    if (AdbAutoEnable.canWrite(app)) "adb: право WRITE_SECURE_SETTINGS выдано — после перезагрузки EvoDeck поднимет ADB сам"
                    else "adb: право WRITE_SECURE_SETTINGS НЕ выдано (код ${r.exitCode}: ${r.output.trim().take(120)}) — после перезагрузки ADB может не подняться"
                )
            }
            if (!portDone) {
                val out = adb.shell(PORT_CMD).output
                portDone = portReady(out)
                if (!portDone) note("port", "adb: persist.adb.tcp.port не закреплён (${out.trim().take(60)}) — после перезагрузки порт может быть закрыт")
            }
        }.onFailure { note("fail", "adb: закрепление не удалось — ${it.message ?: it.javaClass.simpleName}") }
    }
}
