package com.evolute.evodeck.core.navi

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.evolute.evodeck.core.assist.MicWatch
import com.evolute.evodeck.core.perm.A11yRebind
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Читает радарные предупреждения Яндекс Навигатора через AccessibilityService.
 *
 * View-id экрана Навигатора: `alertradartitle`,
 * `alertradardescr`, `alertdist`, `alertspeed`, `alertcurspeed`,
 * `alertspeedkmh`; ограничение скорости — `text_speedlimit`.
 * Пакеты: `ru.yandex.yandexnavi` и `ru.yandex.yandexmaps`.
 *
 * Камеры и знаки только читает и складывает в [NaviMonitor]. По кнопке руля нажимает голосовой поиск Навигатора ([requestVoiceClick]),
 * а голосу EvoDeck отдаёт окно Навигатора или плеера ([window]). Требует включения в «Специальные возможности».
 *
 * Чужое окно читаем только в своём потоке: каждый запрос узла ждёт main-поток того приложения, до 5 с, если оно занято (Навигатор на
 * холодном старте). На нашем main это был бы ANR.
 */
class NaviAccessibilityService : AccessibilityService() {

    private val packages = setOf(
        NaviVoiceControl.PKG,
        "ru.yandex.yandexmaps"
    )
    private val worker = HandlerThread("evodeck-a11y").apply { start() }
    private val handler = Handler(worker.looper)
    private val clickSeq = AtomicInteger()
    private val gates = ConcurrentHashMap<String, EventGate>()
    /** Окно последнего события пакета: активным может быть чужое. */
    private val eventWindow = ConcurrentHashMap<String, Int>()

    companion object {
        /**
         * Навигатор 31.1.3: кнопка `control_voice_search_image` находится сразу после
         * открытия/возврата окна; на холодном старте карта поднимается до ~6 с.
         * Срок — по часам, а не по числу попыток: одна попытка у занятого Навигатора идёт секунды.
         */
        internal const val CLICK_BUDGET_MS = 8_000L
        private const val CLICK_STEP_MS = 250L
        /** После отказа Навигатора: окно уже есть, но кнопка ещё не готова. */
        private const val REJECTED_STEP_MS = 500L
        /** Кнопка появилась к самому концу срока: одно нажатие по уже найденной, новых поисков нет. */
        internal const val LAST_CHANCE_MS = 1_500L
        private const val WALK_DEPTH = 10
        private const val WALK_NODES = 60
        /** Не чаще 4 раз в секунду на пакет: карта шлёт TYPE_WINDOW_CONTENT_CHANGED сплошным потоком. */
        private const val EVENT_MIN_MS = 250L
        @Volatile private var connected: NaviAccessibilityService? = null

        val isConnected: Boolean get() = connected != null

        /** Подключена ли служба и видит ли окна. Спрашивает только систему, чужих приложений не ждёт; не с главного потока. */
        internal fun health(): A11yRebind.Local {
            val s = connected ?: return A11yRebind.Local.OFF
            return if (runCatching { s.windows.isNotEmpty() }.getOrDefault(false)) A11yRebind.Local.OK else A11yRebind.Local.BLIND
        }

        /** Окно именно [pkg] или null. Ждёт чужой main до 5 с: только из рабочего потока. */
        fun window(pkg: String): AccessibilityNodeInfo? = connected?.rootOf(pkg)

        /**
         * Нажать голосовую кнопку Навигатора. Не на переднем плане — сначала [open] (null или причина отказа): кнопка живёт в его окне.
         * [clicked] — сразу после нажатия, со списком записей с микрофона до него. Всё идёт в потоке службы, вызывающий не ждёт. Новое
         * нажатие отменяет прежнее. [blind] — служба не видит ни одного окна: чинить её, а не Навигатор. false — служба не подключена.
         */
        fun requestVoiceClick(open: () -> String?, log: (String) -> Unit, blind: () -> Unit, clicked: (Set<Int>?) -> Unit): Boolean {
            val s = connected ?: return false
            val ask = Ask(s.clickSeq.incrementAndGet(), open, log, blind, clicked)
            return s.handler.post { s.beginVoice(ask) }
        }
    }

    private class Ask(
        val seq: Int, val open: () -> String?, val log: (String) -> Unit, val blind: () -> Unit, val clicked: (Set<Int>?) -> Unit
    ) {
        val trace = VoiceClickTrace()
    }

    private fun stale(ask: Ask) = connected !== this || ask.seq != clickSeq.get()

    private fun beginVoice(ask: Ask) {
        if (stale(ask)) return
        // Навигатор уже на экране — ссылкой не дёргаем: лишний LaunchActivity и мигание фокуса.
        if (rootInActiveWindow?.packageName?.toString() != NaviVoiceControl.PKG) {
            ask.open()?.let { why ->
                ask.log("голос: Навигатор не открылся — $why")
                return
            }
        }
        clickVoice(ask, SystemClock.elapsedRealtime() + CLICK_BUDGET_MS)
    }

    private fun clickVoice(ask: Ask, until: Long) {
        if (stale(ask)) return
        val trace = ask.trace
        trace.nextTry()
        val mic = MicWatch.sessions(this)
        val hit = findAndClickVoice(trace) { stale(ask) || trace.unanswered || SystemClock.elapsedRealtime() >= until }
        if (finished(ask, hit, mic)) return
        if (stale(ask)) return
        val step = if (trace.rejectedNow) REJECTED_STEP_MS else CLICK_STEP_MS
        if (SystemClock.elapsedRealtime() + step < until) {
            handler.postDelayed({ clickVoice(ask, until) }, step)
            return
        }
        giveUp(ask, until)
    }

    /** Нажата либо нажатие ушло без ответа: в обоих случаях больше не нажимаем, а слушает ли — покажет микрофон. */
    private fun finished(ask: Ask, hit: String?, mic: Set<Int>?): Boolean {
        if (hit != null) ask.log("голос: Навигатор: нажата кнопка голосового поиска ($hit)")
        else if (ask.trace.unanswered) ask.log(ask.trace.unansweredText())
        else return false
        ask.clicked(mic)
        return true
    }

    /**
     * Срок вышел. Диагностика всё равно обходит окно, и кнопка нередко появляется как раз к ней (журнал 28.12.2026, 16:50:56) —
     * такую нажимаем один раз, а не только упоминаем в журнале.
     */
    private fun giveUp(ask: Ask, until: Long) {
        val trace = ask.trace
        val scan = scanVoiceIds()
        val button = scan.button
        if (button != null) {
            val mic = MicWatch.sessions(this)
            val clicked = clickIfReady(button, idOf(button), trace, cached = true) {
                stale(ask) || trace.unanswered || SystemClock.elapsedRealtime() >= until + LAST_CHANCE_MS
            }
            if (finished(ask, if (clicked) "${idOf(button)}, в последний момент" else null, mic)) return
        }
        if (stale(ask)) return
        val seen = windows.mapNotNull { it.root?.packageName?.toString() }
        val active = rootInActiveWindow?.packageName?.toString()
        ask.log(trace.failText(seen, active, scan.ids, SystemClock.elapsedRealtime() - (until - CLICK_BUDGET_MS)))
        if (VoiceClickTrace.blind(seen, active)) ask.blind()
    }

    private class Scan(val ids: String, val button: AccessibilityNodeInfo?)

    /** Короткая диагностика только при отказе: какие id/описания с voice/alice/mic есть в активном окне и нет ли среди них самой кнопки. */
    private fun scanVoiceIds(): Scan {
        val root = rootInActiveWindow?.takeIf { it.packageName?.toString() == NaviVoiceControl.PKG } ?: return Scan("", null)
        val out = ArrayList<String>()
        var button: AccessibilityNodeInfo? = null
        val budget = intArrayOf(100)
        fun scan(n: AccessibilityNodeInfo, depth: Int) {
            if (depth > 12 || budget[0]-- <= 0 || out.size >= 8) return
            val id = n.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
            val d = n.contentDescription?.toString()?.lowercase().orEmpty()
            val hit = id.contains("voice") || id.contains("alice") || id.contains("mic") ||
                id.contains("search") || d.contains("голос") || d.contains("алис")
            if (hit) out += (id.ifEmpty { d }).take(40)
            // Из нескольких подходящих берём ту, что видна: скрытая копия бывает у другого режима карты.
            if (NaviVoiceControl.matches(n.viewIdResourceName, n.contentDescription?.toString()) && (button == null || !ours(button) && ours(n))) button = n
            for (i in 0 until n.childCount) {
                val c = runCatching { n.getChild(i) }.getOrNull() ?: continue
                scan(c, depth + 1)
                if (out.size >= 8) return
            }
        }
        runCatching { scan(root, 0) }
        return Scan(out.distinct().joinToString("|"), button)
    }

    /** [stop] — нажатие отменено, ушло без ответа или срок вышел: дальше ничего не ищем и не нажимаем. */
    private fun findAndClickVoice(trace: VoiceClickTrace, stop: () -> Boolean): String? {
        // Только окна Навигатора: обход всего дерева SystemUI занимал десятки секунд. Активное — первым: остальные чаще всего не нужны.
        val active = rootInActiveWindow?.takeIf { it.packageName?.toString() == NaviVoiceControl.PKG }
        val roots = if (active != null) listOf(active)
            else windows.mapNotNull { it.root }.filter { it.packageName?.toString() == NaviVoiceControl.PKG }
        for (root in roots) {
            for (id in NaviVoiceControl.IDS) {
                if (stop()) return null
                val nodes = runCatching { root.findAccessibilityNodeInfosByViewId("${NaviVoiceControl.PKG}:id/$id") }
                    .getOrElse { emptyList() }.orEmpty()
                if (nodes.any { clickIfReady(it, id, trace, cached = false, stop) }) return id
            }
            walk(root, 0, intArrayOf(WALK_NODES), trace, stop)?.let { return it }
        }
        return null
    }

    private fun ours(n: AccessibilityNodeInfo?): Boolean =
        n != null && n.packageName?.toString() == NaviVoiceControl.PKG && n.isVisibleToUser && n.isEnabled

    private fun idOf(n: AccessibilityNodeInfo): String =
        n.viewIdResourceName?.substringAfterLast('/') ?: n.contentDescription?.toString()?.take(40) ?: "кнопка"

    private fun look(n: AccessibilityNodeInfo, name: String, result: ClickResult) = VoiceNode(
        name, n.isVisibleToUser, n.isEnabled, n.isClickable, Rect().also { n.getBoundsInScreen(it) }.toShortString(), result
    )

    private fun performClick(n: AccessibilityNodeInfo, name: String, trace: VoiceClickTrace): Boolean {
        val from = SystemClock.elapsedRealtime()
        val ok = runCatching { n.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
        val result = ClickResult.of(ok, SystemClock.elapsedRealtime() - from)
        trace.seen(look(n, name, result))
        return result == ClickResult.DONE
    }

    /** [cached] — узел пришёл из обхода: его состояние могло устареть, неготовый перечитываем. */
    private fun clickIfReady(n: AccessibilityNodeInfo, name: String, trace: VoiceClickTrace, cached: Boolean, stop: () -> Boolean): Boolean {
        if (stop()) return false
        val ready = ours(n) || cached && runCatching { n.refresh() }.getOrDefault(false) && ours(n)
        if (!ready) {
            trace.seen(look(n, name, ClickResult.NOT_TRIED))
            return false
        }
        if (stop()) return false
        if (performClick(n, name, trace)) return true
        // Клик мог быть на родителе (TextView внутри кнопки) или на дочернем элементе-кнопке. Родитель заметно больше самой кнопки —
        // это уже строка поиска или панель, и её нажатие сделало бы другое.
        var p = runCatching { n.parent }.getOrNull()
        var depth = 0
        while (p != null && depth < 3) {
            if (stop() || !sameButton(n, p)) break
            if (ours(p) && performClick(p, "$name/родитель", trace)) return true
            p = runCatching { p!!.parent }.getOrNull()
            depth++
        }
        for (i in 0 until n.childCount) {
            if (stop()) return false
            val c = runCatching { n.getChild(i) }.getOrNull() ?: continue
            if (ours(c) && performClick(c, "$name/внутри", trace)) return true
        }
        return false
    }

    private fun sameButton(n: AccessibilityNodeInfo, parent: AccessibilityNodeInfo): Boolean {
        val a = Rect().also { n.getBoundsInScreen(it) }
        val b = Rect().also { parent.getBoundsInScreen(it) }
        return NaviVoiceControl.sameButton(a.width(), a.height(), b.width(), b.height())
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, budget: IntArray, trace: VoiceClickTrace, stop: () -> Boolean): String? {
        if (depth > WALK_DEPTH || budget[0]-- <= 0 || stop()) return null
        if (n.packageName?.toString() == NaviVoiceControl.PKG) {
            val id = n.viewIdResourceName
            val desc = n.contentDescription?.toString()
            if (NaviVoiceControl.matches(id, desc) && clickIfReady(n, idOf(n), trace, cached = true, stop)) return idOf(n)
        }
        for (i in 0 until n.childCount) {
            val child = runCatching { n.getChild(i) }.getOrNull() ?: continue
            walk(child, depth + 1, budget, trace, stop)?.let { return it }
        }
        return null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Main: только поставить в очередь. Событие система переиспользует, поэтому нужное берём сейчас.
        val pkg = event?.packageName?.toString()?.takeIf { it.isNotEmpty() } ?: return
        eventWindow[pkg] = event.windowId
        if (pkg !in packages) return
        val gate = gates.getOrPut(pkg) { EventGate(EVENT_MIN_MS) }
        val wait = gate.offer(SystemClock.elapsedRealtime()) ?: return
        handler.postDelayed({
            gate.take(SystemClock.elapsedRealtime())
            if (connected === this) runCatching { read(pkg) }
        }, wait)
    }

    /**
     * Окно именно [pkg]. Активным бывает чужое, и запрос для музыки ушёл бы в поиск Навигатора.
     */
    private fun rootOf(pkg: String): AccessibilityNodeInfo? {
        fun mine(r: AccessibilityNodeInfo?) = r?.takeIf { it.packageName?.toString() == pkg }
        mine(rootInActiveWindow)?.let { return it }
        val id = eventWindow[pkg]
        val all = windows
        return all.firstOrNull { it.id == id }?.let { mine(it.root) } ?: all.firstNotNullOfOrNull { w -> if (w.id == id) null else mine(w.root) }
    }

    private fun read(pkg: String) {
        val root = rootInActiveWindow ?: return
        fun text(id: String): String? = runCatching {
            root.findAccessibilityNodeInfosByViewId("$pkg:id/$id")
                .firstOrNull()
                ?.text
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }.getOrNull()

        val title = text("alertradartitle")
        val descr = text("alertradardescr")
        val distance = text("alertdist")
        val limit = text("text_speedlimit") ?: text("alertspeed")
        val current = text("text_speed_value") ?: text("alertcurspeed") ?: text("alertspeedkmh")
        // Пустой набор — тоже событие: так камера/знак гаснут по TTL, когда UI исчез.
        NaviMonitor.update(this, title, descr, distance, limit, current)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = this
        // После ребута в RAM-канале могла остаться камера прошлой поездки.
        NaviMonitor.clear(this)
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        worker.quit()
        NaviMonitor.clear(this)
        super.onDestroy()
    }

    override fun onInterrupt() = Unit
}
