package com.evolute.evodeck.core.climate

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import com.evolute.evodeck.core.Journal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Прямой клиент вендорского сервиса адаптеров (AIDL com.seres.adapter.ISeresPlatformAdapter).
 *
 * Зачем: `SeresPlatformAdapter` в дочернем `app_process` не подключается
 * (`support=false`, чтение даёт 0), а его загрузка в процессе EvoDeck запускает
 * bind к `com.seres.publicadapter` из системного контекста и падает
 * с `SecurityException: Unable to find app for caller IApplicationThread`.
 * Поэтому работаем напрямую по binder-транзакциям, без классов вендора:
 *   set(key, value) -> String  — транзакция 1
 *   get(key)        -> String  — транзакция 2
 * (коды взяты из дизассемблера `ISeresPlatformAdapter$Stub$Proxy` в SeresHvac.apk).
 */
object HvacServiceClient {
    /**
     * Агрегатор всех адаптеров. `com.seres.hvac/VoiceControlService` здесь быть не должен: из команд он знает только
     * `reset_hvac`, на любую другую отвечает `success` и ничего не делает, а чтение у него всегда пустое
     * (VoiceControlService.java:33,48, прошивка 251231).
     */
    internal val CANDIDATES: List<Pair<String, String>> = listOf(
        "com.seres.publicadapter" to "com.seres.adapter.PublicAdapterService2"
    )
    private const val DESCRIPTOR = "com.seres.adapter.ISeresPlatformAdapter"
    private const val TX_SET = 1
    private const val TX_GET = 2
    private const val TX_SUPPORT = 3

    @Volatile private var binder: IBinder? = null
    @Volatile private var boundTo: ComponentName? = null
    private var connecting = false

    data class Reply(val ok: Boolean, val actual: String?, val note: String)

    private fun log(ctx: Context?, text: String) {
        Journal.line(text)
        runCatching {
            val c = ctx ?: return@runCatching
            java.io.File(c.filesDir, "hvac.log").appendText("${java.util.Date()}  $text\n")
        }
    }

    private fun tryBind(ctx: Context, cn: ComponentName): IBinder? {
        val latch = CountDownLatch(1)
        var got: IBinder? = null
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, b: IBinder?) {
                got = b
                latch.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                binder = null
            }
        }
        val intent = Intent().setComponent(cn)
        val bound = runCatching { ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE) }
            .getOrElse {
                log(ctx, "HVAC bind ${cn.flattenToShortString()}: ${it.javaClass.simpleName}: ${it.message}")
                false
            }
        if (!bound) return null
        latch.await(5, TimeUnit.SECONDS)
        if (got == null) runCatching { ctx.unbindService(conn) }
        return got
    }

    private fun ensure(ctx: Context): IBinder? {
        binder?.let { return it }
        synchronized(this) {
            binder?.let { return it }
            if (connecting) return null
            connecting = true
            try {
                for (cn in CANDIDATES.map { ComponentName(it.first, it.second) }) {
                    val b = tryBind(ctx, cn) ?: continue
                    binder = b
                    boundTo = cn
                    log(ctx, "HVAC bound ${cn.flattenToShortString()}")
                    return b
                }
                log(ctx, "HVAC bind: ни один сервис не ответил")
                return null
            } finally {
                connecting = false
            }
        }
    }

    private fun transact(b: IBinder, code: Int, key: String, value: String?): String? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(key)
            if (value != null) data.writeString(value)
            if (!b.transact(code, data, reply, 0)) return null
            reply.readException()
            return reply.readString()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun set(ctx: Context, key: String, value: String): Reply {
        val b = ensure(ctx) ?: return Reply(false, null, "сервис адаптеров недоступен")
        return try {
            val actual = transact(b, TX_SET, key, value)
            val back = runCatching { transact(b, TX_GET, key, null) }.getOrNull()
            log(ctx, "set $key=$value -> ${actual ?: "null"} readback=${back ?: "null"}")
            verdict(value, actual, back)
        } catch (t: Throwable) {
            log(ctx, "HVAC set $key: ${t.javaClass.simpleName}: ${t.message}")
            Reply(false, null, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Успех — только если чтение вернуло записанное. `success` на [answer] ничего не доказывает: так же отвечает
     * и служба, которая ключа не знает.
     */
    internal fun verdict(value: String, answer: String?, back: String?): Reply {
        val error = listOf(answer, back).firstOrNull { it?.startsWith("SeresError") == true }
        if (error != null) return Reply(false, back, error)
        if (back.isNullOrBlank()) return Reply(false, null, "не подтверждено: чтение пустое (ответ ${answer ?: "null"})")
        val want = value.trim().toDoubleOrNull()
        val got = back.trim().toDoubleOrNull()
        val same = if (want != null && got != null) kotlin.math.abs(want - got) < 0.01 else back.trim() == value.trim()
        return if (same) Reply(true, back, "ok") else Reply(false, back, "не подтверждено: прочитано $back вместо $value")
    }

    fun get(ctx: Context, key: String): String? {
        val b = ensure(ctx) ?: return null
        return runCatching { transact(b, TX_GET, key, null) }.getOrNull()
    }

    /** `getSupport(key)` (транзакция 3): поддерживает ли сервис ключ. */
    fun support(ctx: Context, key: String): String? {
        val b = ensure(ctx) ?: return null
        return runCatching { transact(b, TX_SUPPORT, key, null) }.getOrNull()
    }

    /** Диагностика: support + get + set в одном вызове, всё в hvac.log. */
    fun probe(ctx: Context, key: String, value: String?): String {
        val b = ensure(ctx) ?: return "no-service"
        val sup = runCatching { transact(b, TX_SUPPORT, key, null) }.getOrNull()
        val before = runCatching { transact(b, TX_GET, key, null) }.getOrNull()
        var after: String? = null
        var setRes: String? = null
        if (value != null) {
            setRes = runCatching { transact(b, TX_SET, key, value) }.getOrNull()
            Thread.sleep(1000)
            after = runCatching { transact(b, TX_GET, key, null) }.getOrNull()
        }
        val msg = "probe $key support=$sup before=$before set=$setRes after=$after"
        log(ctx, msg)
        return msg
    }

    fun boundComponent(): String? = boundTo?.flattenToShortString()
}
