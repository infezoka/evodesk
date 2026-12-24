package com.evolute.evodeck.core.cluster

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import ts.car.cluster.common.IClusterCommCallback
import ts.car.cluster.common.IClusterCommService

/**
 * Штатное переключение приборки F515 в «режим карты» (3D-машина и разметка скрыты).
 *
 * Путь команды (разбор — `docs/QNX-SCREEN-MODE.md`):
 * `ClusterCoreService` (`IClusterCommService.sendCommand(64, bundle)`) → внутренняя шина
 * `implementation.d` → подписчик команды 64 `ClusterFoundationInteract` (тот же процесс) →
 * `ClusterAdapter.handleDataToCluster` → `RpcClient` → FDBus `svc://ClusterIviAndroidBus` →
 * QNX `ivid`, который сам публикует `androidFullMapSts` в PPS.
 *
 * Две команды `sendCommand(64, …)`, как у Seres Settings:
 * `{DATA_TYPE=39, CLUSTER_MODE=1|0}`, затем `{DATA_TYPE=50, FULL_MAP_STATE_REQ=0|1}`
 * (0 — войти, 1 — выйти). Ответ QNX приходит подписчикам команды 32 как
 * `DATA_TYPE=53`, `FULL_MAP_STATE_RESP` (long): 1 — карта, 2 — обычный вид, 0 — карта отложена:
 * `ivid` не даёт её, пока ведёт помощник водителя или открыт экран зарядки (internal ADAS notes).
 *
 * Разрешение `car.permission.CAR_CLUSTER_COMMUNICATION` — normal, системная подпись не нужна.
 */
object ClusterMode {

    private const val TAG = "EvoClusterMode"
    private const val PKG = "com.ts.car.cluster.service"
    private const val CLS = "com.ts.car.cluster.service.ClusterCoreService"

    /** Command id, на который подписан адаптер Android→QNX (`ClusterAdapter.sRegCmds`). */
    private const val CMD_TO_CLUSTER = 64

    /** Command id, которым адаптер раздаёт ответы QNX приложениям. */
    private const val CMD_FROM_CLUSTER = 32

    private const val DATA_TYPE_CLUSTER_MODE = 39
    private const val DATA_TYPE_FULL_MAP_REQ = 50
    private const val DATA_TYPE_FULL_MAP_RESP = 53

    /**
     * Значения `FULL_MAP_STATE_REQ`, как у Seres Settings: 0 — startFullScreenProject,
     * 1 — stopFullScreenProject (`RpcClient.FULL_MAP_REQ_VALUE`).
     */
    private const val FULL_MAP_START = 0
    private const val FULL_MAP_STOP = 1

    private const val RESP_FULL_MAP = 1L

    private const val RESP_WAIT_MS = 2_000L
    private const val BIND_TIMEOUT_MS = 5_000L

    /** Пришла ли приборка в нужный режим. Ответа нет — режим и так был нужный (повтор команды) или QNX промолчал. */
    internal fun reached(map: Boolean, resp: Long?): Boolean = resp == null || (resp == RESP_FULL_MAP) == map

    /**
     * @param map true — режим карты (3D-машина и разметка скрыты), false — обычный режим.
     * @param onResult вызывается один раз: команда отправлена и приборка не ответила другим режимом.
     */
    fun setMapMode(ctx: Context, map: Boolean, onResult: (Boolean) -> Unit = {}) {
        val app = ctx.applicationContext
        step(app, "enter map=$map")
        val intent = Intent().setComponent(ComponentName(PKG, CLS))
        val done = AtomicBoolean(false)
        val handler = Handler(Looper.getMainLooper())

        lateinit var conn: ServiceConnection
        val timeout = Runnable {
            step(app, "timeout")
            if (done.compareAndSet(false, true)) {
                runCatching { app.unbindService(conn) }
                onResult(false)
            }
        }

        fun finish(ok: Boolean, unbind: Boolean = false) {
            if (done.compareAndSet(false, true)) {
                handler.removeCallbacks(timeout)
                if (unbind) runCatching { app.unbindService(conn) }
                onResult(ok)
            }
        }

        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null) {
                    step(app, "binder == null")
                    finish(false, unbind = true)
                    return
                }
                // Связь есть: дальше срок свой — ответ приборки и запас на сами вызовы.
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout, RESP_WAIT_MS + 1_000L)
                thread(name = "EvoClusterMode") {
                    var svc: IClusterCommService? = null
                    var cb: IClusterCommCallback? = null
                    var registered = false
                    try {
                        svc = IClusterCommService.Stub.asInterface(binder)
                        val last = AtomicReference<Long?>()
                        val resp = CountDownLatch(1)
                        cb = object : IClusterCommCallback.Stub() {
                            override fun onReceiveCommand(bundle: Bundle?) {
                                if (bundle?.getInt("DATA_TYPE", -1) != DATA_TYPE_FULL_MAP_RESP) return
                                @Suppress("DEPRECATION")
                                val state = (bundle.get("FULL_MAP_STATE_RESP") as? Number)?.toLong()
                                step(app, "resp FULL_MAP_STATE_RESP=$state")
                                last.set(state)
                                if (reached(map, state)) resp.countDown()
                            }
                        }
                        // Подписка — чтобы узнать итог; на отправку не влияет.
                        registered = runCatching { svc.registerCallback(CMD_FROM_CLUSTER, cb) }
                            .getOrDefault(false)
                        // Тот же порядок, что у Seres Settings (DisPlayViewModel.setClusterMode).
                        val mode = Bundle().apply {
                            putInt("DATA_TYPE", DATA_TYPE_CLUSTER_MODE)
                            putInt("CLUSTER_MODE", if (map) 1 else 0)
                        }
                        val full = Bundle().apply {
                            putInt("DATA_TYPE", DATA_TYPE_FULL_MAP_REQ)
                            putInt("FULL_MAP_STATE_REQ", if (map) FULL_MAP_START else FULL_MAP_STOP)
                        }
                        svc.sendCommand(CMD_TO_CLUSTER, mode)
                        svc.sendCommand(CMD_TO_CLUSTER, full)
                        step(app, "sent cmd=$CMD_TO_CLUSTER $mode $full register32=$registered")
                        if (registered && !resp.await(RESP_WAIT_MS, TimeUnit.MILLISECONDS)) {
                            step(app, last.get()?.let { "режим не принят: $it" } ?: "no resp in ${RESP_WAIT_MS}ms")
                        }
                        finish(reached(map, last.get()))
                    } catch (t: Throwable) {
                        step(app, "send failed: ${t.javaClass.simpleName} ${t.message}")
                        Log.w(TAG, "send failed: ${t.message}")
                        finish(false)
                    } finally {
                        if (registered) runCatching { svc?.unregisterCallback(CMD_FROM_CLUSTER, cb) }
                        runCatching { app.unbindService(this) }
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                step(app, "service disconnected")
                finish(false, unbind = true)
            }

            override fun onNullBinding(name: ComponentName?) {
                step(app, "null binding")
                finish(false, unbind = true)
            }

            override fun onBindingDied(name: ComponentName?) {
                step(app, "binding died")
                finish(false, unbind = true)
            }
        }

        handler.postDelayed(timeout, BIND_TIMEOUT_MS)
        val bound = runCatching {
            app.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.onFailure { step(app, "bind threw: ${it.message}") }.getOrDefault(false)
        step(app, "bind=$bound")
        if (!bound) {
            handler.removeCallbacks(timeout)
            finish(false)
        }
    }

    /** Пишет шаг в файл: на этой прошивке logcat приложения не виден. */
    private fun step(ctx: Context, line: String) {
        Log.i(TAG, line)
        runCatching {
            File(ctx.filesDir, "cluster_mode.log")
                .appendText("${System.currentTimeMillis()} $line\n")
        }
    }

    /** Есть ли на машине штатный сервис кластера. */
    fun isAvailable(ctx: Context): Boolean = runCatching {
        ctx.packageManager.getServiceInfo(ComponentName(PKG, CLS), 0) != null
    }.getOrDefault(false)
}
