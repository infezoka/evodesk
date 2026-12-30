package com.evolute.evodeck.core.navi.car

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.location.Location
import android.os.IBinder
import android.view.Surface
import androidx.car.app.AppInfo
import androidx.car.app.CarContext
import androidx.car.app.FailureResponse
import androidx.car.app.HandshakeInfo
import androidx.car.app.IAppHost
import androidx.car.app.IAppManager
import androidx.car.app.ICarApp
import androidx.car.app.ICarHost
import androidx.car.app.IOnDoneCallback
import androidx.car.app.ISurfaceCallback
import androidx.car.app.SurfaceContainer
import androidx.car.app.constraints.IConstraintHost
import androidx.car.app.model.CarText
import androidx.car.app.model.Distance
import androidx.car.app.model.TemplateWrapper
import androidx.car.app.navigation.INavigationHost
import androidx.car.app.navigation.model.NavigationTemplate
import androidx.car.app.navigation.model.RoutingInfo
import androidx.car.app.navigation.model.Step
import androidx.car.app.navigation.model.TravelEstimate
import androidx.car.app.navigation.model.Trip
import androidx.car.app.serialization.Bundleable
import androidx.car.app.versioning.CarAppApiLevels
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Одна сессия Android for Cars, где EvoDeck — экран машины («хост»), а Навигатор — приложение. Протокол открытый, библиотека
 * `androidx.car.app`. EvoDeck называется своим именем; не признает — сессия на этом кончается, обхода проверки нет.
 */
@SuppressLint("RestrictedApi")
internal class NaviMapSession(private val app: ICarApp, private val host: String, private val log: (String) -> Unit) {

    class Stop(val step: String, val reason: String, val unknownHost: Boolean) : Exception(reason)

    /** Имена служб, которые приложение просило у хоста. */
    val asked: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    @Volatile var trip = NaviMapReport.Trip()
        private set
    @Volatile var template: String? = null
        private set
    private val surface = CompletableDeferred<ISurfaceCallback>()
    @Volatile private var manager: IAppManager? = null

    private val appHost = object : IAppHost.Stub() {
        override fun invalidate() = pull()
        override fun showToast(text: CharSequence?, duration: Int) = log("сообщение Навигатора: ${text?.length ?: 0} зн.")
        override fun setSurfaceCallback(callback: ISurfaceCallback?) {
            log(if (callback == null) "окно карты: отказался" else "окно карты: просит")
            callback?.let(surface::complete)
        }
        override fun sendLocation(location: Location?) = Unit
        override fun showAlert(alert: Bundleable?) = log("предупреждение Навигатора")
        override fun dismissAlert(alertId: Int) = Unit
        override fun openMicrophone(request: Bundleable?): Bundleable? = null
    }

    private val navigationHost = object : INavigationHost.Stub() {
        override fun navigationStarted() = log("ведение началось")
        override fun navigationEnded() = log("ведение закончилось")
        override fun updateTrip(trip: Bundleable?) {
            val t = runCatching { trip?.get() as? Trip }.onFailure { log("поездка не разобрана: ${it.javaClass.simpleName}") }.getOrNull() ?: return
            t.steps.firstOrNull()?.let(::step)
            t.stepTravelEstimates.firstOrNull()?.let { e -> add(NaviMapReport.Trip(distance = distance(e.remainingDistance))) }
            t.destinationTravelEstimates.firstOrNull()?.let(::destination)
        }
    }

    private val constraintHost = object : IConstraintHost.Stub() {
        override fun getContentLimit(contentType: Int): Int = 6
        override fun isAppDrivenRefreshEnabled(): Boolean = true
    }

    private val carHost = object : ICarHost.Stub() {
        override fun startCarApp(intent: Intent?) = log("просит открыть экран: ${intent?.action}")
        override fun finish() = log("Навигатор закрыл сессию")
        override fun getHost(type: String?): IBinder? {
            val known = when (type) {
                CarContext.APP_SERVICE -> appHost
                CarContext.NAVIGATION_SERVICE -> navigationHost
                CarContext.CONSTRAINT_SERVICE -> constraintHost
                else -> null
            }
            asked += if (known == null) "$type?" else "$type"
            return known
        }
    }

    /** Уровни API приложения: «1…7». */
    suspend fun hello(): String {
        val info = call("знакомство") { app.getAppInfo(it) } as? AppInfo
        val api = minOf(info?.latestCarAppApiLevel ?: CarAppApiLevels.getLatest(), CarAppApiLevels.getLatest())
        call("проверка программы") { app.onHandshakeCompleted(Bundleable.create(HandshakeInfo(host, api)), it) }
        return "${info?.minCarAppApiLevel ?: "?"}…${info?.latestCarAppApiLevel ?: "?"}"
    }

    suspend fun open(intent: Intent, config: Configuration) {
        call("запуск") { app.onAppCreate(carHost, intent, config, it) }
        call("показ") { app.onAppStart(it) }
        call("показ") { app.onAppResume(it) }
        runCatching { manager = IAppManager.Stub.asInterface(managerBinder()) }
        pull()
    }

    /** Навигатор попросил окно — отдаём [s]. false — за [waitMs] не попросил. */
    suspend fun give(s: Surface, w: Int, h: Int, dpi: Int, waitMs: Long): Boolean {
        val cb = withTimeoutOrNull(waitMs) { surface.await() } ?: return false
        val area = Rect(0, 0, w, h)
        call("окно карты") { cb.onSurfaceAvailable(Bundleable.create(SurfaceContainer(s, w, h, dpi)), it) }
        call("окно карты") { cb.onVisibleAreaChanged(area, it) }
        call("окно карты") { cb.onStableAreaChanged(area, it) }
        return true
    }

    /** Навигатор должен отпустить окно до того, как мы его закроем. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun close(s: Surface, w: Int, h: Int, dpi: Int) {
        val cb = if (surface.isCompleted) surface.getCompleted() else null
        quiet { cb?.onSurfaceDestroyed(Bundleable.create(SurfaceContainer(s, w, h, dpi)), it) ?: it.onSuccess(null) }
        quiet { app.onAppPause(it) }
        quiet { app.onAppStop(it) }
    }

    private suspend fun managerBinder(): IBinder? {
        // Ответ — сам IBinder внутри Bundleable.
        val r = call("шаблон") { app.getManager(CarContext.APP_SERVICE, it) }
        return r as? IBinder ?: (r as? android.os.IInterface)?.asBinder()
    }

    private fun pull() {
        val m = manager ?: return
        runCatching {
            m.getTemplate(object : IOnDoneCallback.Stub() {
                override fun onSuccess(response: Bundleable?) {
                    runCatching { (response?.get() as? TemplateWrapper)?.let(::read) }
                        .onFailure { log("шаблон не разобран: ${it.javaClass.simpleName}") }
                }
                override fun onFailure(failure: Bundleable?) = log("шаблон не отдан")
            })
        }
    }

    private fun read(w: TemplateWrapper) {
        val t = w.template
        val name = t.javaClass.simpleName
        if (template != name) log("шаблон: $name")
        template = name
        if (t !is NavigationTemplate) return
        (t.navigationInfo as? RoutingInfo)?.takeUnless { it.isLoading }?.let { r ->
            r.currentStep?.let(::step)
            add(NaviMapReport.Trip(distance = distance(r.currentDistance)))
        }
        t.destinationTravelEstimate?.let(::destination)
    }

    private fun step(s: Step) = add(
        NaviMapReport.Trip(
            maneuver = s.maneuver?.let { NaviMapReport.maneuver(it.type) },
            road = text(s.road) ?: text(s.cue),
            lanes = s.lanes.size
        )
    )

    private fun destination(e: TravelEstimate) = add(
        NaviMapReport.Trip(
            arrival = e.arrivalTimeAtDestination?.let { a ->
                SimpleDateFormat("HH:mm", Locale.ROOT).apply {
                    timeZone = TimeZone.getTimeZone("GMT").apply { rawOffset = a.zoneOffsetSeconds * 1000 }
                }.format(Date(a.timeSinceEpochMillis))
            },
            remaining = distance(e.remainingDistance)
        )
    )

    @Synchronized
    private fun add(t: NaviMapReport.Trip) {
        if (trip.isEmpty && !t.isEmpty) log("пришли данные о маршруте")
        trip = trip.plus(t)
    }

    private fun text(t: CarText?): String? = t?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    private fun distance(d: Distance?): String? = d?.let {
        val unit = when (it.displayUnit) {
            Distance.UNIT_METERS -> "м"
            Distance.UNIT_KILOMETERS, Distance.UNIT_KILOMETERS_P1 -> "км"
            else -> "ед. ${it.displayUnit}"
        }
        val v = it.displayDistance
        "${if (v == Math.rint(v)) v.toLong().toString() else String.format(Locale.ROOT, "%.1f", v)} $unit"
    }

    /** Один вызов с ответом. Нет ответа за [CALL_MS] или отказ — [Stop]. */
    private suspend fun call(step: String, send: (IOnDoneCallback) -> Unit): Any? {
        val r = withTimeoutOrNull(CALL_MS) {
            suspendCancellableCoroutine<Result<Any?>> { c ->
                val cb = object : IOnDoneCallback.Stub() {
                    override fun onSuccess(response: Bundleable?) {
                        if (c.isActive) c.resume(runCatching { response?.get() })
                    }
                    override fun onFailure(failure: Bundleable?) {
                        val f = runCatching { failure?.get() as? FailureResponse }.getOrNull()
                        val security = f?.errorType == FailureResponse.SECURITY_EXCEPTION
                        if (c.isActive) c.resume(
                            Result.failure(Stop(step, NaviMapReport.reason(f?.stackTrace), NaviMapReport.isUnknownHost(f?.stackTrace, security)))
                        )
                    }
                }
                runCatching { send(cb) }.onFailure {
                    if (c.isActive) c.resume(Result.failure(Stop(step, NaviMapReport.reason(it.toString()), it is SecurityException)))
                }
            }
        } ?: throw Stop(step, "нет ответа за ${CALL_MS / 1000} с", false)
        val e = r.exceptionOrNull() ?: return r.getOrNull().also { log("$step: готово") }
        throw e as? Stop ?: Stop(step, NaviMapReport.reason(e.toString()), false)
    }

    private suspend fun quiet(send: (IOnDoneCallback) -> Unit) {
        withTimeoutOrNull(CLOSE_MS) {
            suspendCancellableCoroutine<Unit> { c ->
                val cb = object : IOnDoneCallback.Stub() {
                    override fun onSuccess(response: Bundleable?) { if (c.isActive) c.resume(Unit) }
                    override fun onFailure(failure: Bundleable?) { if (c.isActive) c.resume(Unit) }
                }
                runCatching { send(cb) }.onFailure { if (c.isActive) c.resume(Unit) }
            }
        }
    }

    private companion object {
        const val CALL_MS = 8_000L
        const val CLOSE_MS = 1_500L
    }
}
