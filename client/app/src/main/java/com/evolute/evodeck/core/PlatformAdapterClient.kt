package com.evolute.evodeck.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import com.evolute.evodeck.core.compat.WriteGate
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Прямой клиент вендорского `ISeresPlatformAdapter` (com.seres.publicadapter).
 *
 * В отличие от `SeresPlatformAdapter` в холодном `app_process` (support=false,
 * чтение возвращает 0), bind из процесса EvoDeck даёт рабочие `set`/`get`:
 *   TX_SET=1  (key, value) -> String
 *   TX_GET=2  (key)        -> String
 *   TX_SUPPORT=3 (key)     -> String
 * Коды взяты из `ISeresPlatformAdapter$Stub$Proxy` (см. HvacServiceClient).
 * Нужен для режима езды/тяги и яркости приборки без агента.
 */
object PlatformAdapterClient {

    private val COMPONENT = ComponentName(
        "com.seres.publicadapter",
        "com.seres.adapter.PublicAdapterService2"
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
            val f = File(c.filesDir, "platform-adapter.log")
            if (f.length() > 32 * 1024) f.writeText("")
            f.appendText("${System.currentTimeMillis()} $text\n")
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
                log(ctx, "bind ${cn.flattenToShortString()}: ${it.javaClass.simpleName}: ${it.message}")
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
                val b = tryBind(ctx.applicationContext, COMPONENT) ?: return null
                binder = b
                boundTo = COMPONENT
                log(ctx, "bound ${COMPONENT.flattenToShortString()}")
                return b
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

    fun get(ctx: Context, key: String): String? {
        val b = ensure(ctx) ?: return null
        return runCatching { transact(b, TX_GET, key, null) }.getOrNull()
    }

    fun support(ctx: Context, key: String): String? {
        val b = ensure(ctx) ?: return null
        return runCatching { transact(b, TX_SUPPORT, key, null) }.getOrNull()
    }

    /** Единственная запись в адаптер; на непроверенной прошивке закрыта, кроме яркости экранов ([WriteGate]). */
    fun set(ctx: Context, key: String, value: String): Reply {
        WriteGate.adapterRefusal(key)?.let {
            log(ctx, "set $key: запись закрыта — $it")
            return Reply(false, null, it)
        }
        val b = ensure(ctx) ?: return Reply(false, null, "сервис недоступен")
        return try {
            val actual = transact(b, TX_SET, key, value)
            val back = runCatching { transact(b, TX_GET, key, null) }.getOrNull()
            log(ctx, "set $key=$value -> ${actual ?: "null"} readback=${back ?: "null"}")
            Reply(true, actual ?: back, if (back == null) "принято, ответа нет" else "ok")
        } catch (t: Throwable) {
            log(ctx, "set $key: ${t.javaClass.simpleName}: ${t.message}")
            Reply(false, null, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun boundComponent(): String? = boundTo?.flattenToShortString()
}
