package com.evolute.evodeck.core

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Чистые решения для [SelinuxWindow] (JVM-тесты). */
object SelinuxWindowPolicy {
    /** Окно permissive не дольше: только на запуск EvoCar/демона. */
    const val WINDOW_MS = 3_000L

    /**
     * Не больше окон за [LIMIT_INTERVAL_MS] (каждое — глобальный permissive на ≤ [WINDOW_MS]).
     * Лимит скользящий: процесс живёт неделями, и пожизненный счётчик после серии снов навсегда
     * оставлял бы машину без потока данных.
     */
    const val MAX_WINDOWS = 20
    const val LIMIT_INTERVAL_MS = 60 * 60_000L

    /** Поток машины: своя квота, чтобы климат, ПТФ-мост и снимки не съели его окна (и наоборот). */
    const val VEHICLE_TAG = "vehicle"

    /**
     * Обучение действиям: одно окно на сеанс, на запуск процесса чтения (LearnReader). `compat` — снимок свойств и
     * запасной путь обучения, когда этот процесс не поднялся.
     */
    const val LEARN_TAG = "learn"

    /**
     * Диагностика: обучение действиям, снимок свойств, разовое чтение оборотов. Берут из общей квоты не всё —
     * [RESERVED] окон остаётся климату и мосту ПТФ. 25.12.2026 обучение потратило все 20 окон за 9 минут, и до конца
     * часа демон климата после сбоя не поднялся бы.
     */
    val DIAG_TAGS = setOf(LEARN_TAG, "compat", "rpm-dump")
    const val RESERVED = 5

    /** Строка `EVOCAR_FAIL …` похожа на отказ binder (SELinux / мёртвый car_service). */
    fun binderFail(line: String?): Boolean {
        val s = line.orEmpty()
        return listOf("DeadObject", "Transaction failed", "remote process probably died", "avc:", "SecurityException")
            .any { s.contains(it, ignoreCase = true) }
    }

    /** Вывод `getenforce`: true — Enforcing, false — Permissive/Disabled, null — непонятно. */
    fun parseEnforce(out: String?): Boolean? {
        val s = AdbRootPolicy.firstLine(out)
        return when {
            s.equals("Enforcing", ignoreCase = true) || s == "1" -> true
            s.equals("Permissive", ignoreCase = true) || s.equals("Disabled", ignoreCase = true) || s == "0" -> false
            else -> null
        }
    }

    /** Моменты открытия по квотам: поток машины и все остальные. */
    private val vehicle = ArrayDeque<Long>()
    private val common = ArrayDeque<Long>()

    /** true — квота [tag] не исчерпана (окно учтено). [nowMs] — монотонные часы. */
    @Synchronized
    fun claim(tag: String, nowMs: Long): Boolean {
        if (waitMs(tag, nowMs) > 0L) return false
        queue(tag).addLast(nowMs)
        return true
    }

    /** Через сколько [tag] снова сможет открыть окно; 0 — уже может. */
    @Synchronized
    fun waitMs(tag: String, nowMs: Long): Long {
        val q = queue(tag)
        while (q.isNotEmpty() && nowMs - q.first() >= LIMIT_INTERVAL_MS) q.removeFirst()
        val limit = if (tag in DIAG_TAGS) MAX_WINDOWS - RESERVED else MAX_WINDOWS
        // Сколько самых старых окон должно выйти из часа, чтобы стало меньше лимита.
        return if (q.size < limit) 0L else q.elementAt(q.size - limit) + LIMIT_INTERVAL_MS - nowMs
    }

    private fun queue(tag: String) = if (tag == VEHICLE_TAG) vehicle else common

    @Synchronized
    internal fun resetForTest() {
        vehicle.clear()
        common.clear()
    }
}

/**
 * Короткое окно `setenforce 0` на запуск моста ПТФ, EvoHvacDaemon и разовых чтений; потоку EvoCar — только
 * запасной путь ([EvoCarLaunch]: обычно он идёт из домена shell в Enforcing). ADB-соединение
 * (не трогает поток EvoCar). Enforcing возвращается: [close] (после первых данных),
 * по таймеру [SelinuxWindowPolicy.WINDOW_MS] и в finally вызывающего — что раньше.
 *
 * Окна хватает на получение binder `ICarProperty`: политика запрещает только его передачу в домен su
 * (avc transfer carservice_app → su, docs/FOG-BRAKE.md), дальнейшие вызовы идут и в Enforcing.
 */
class SelinuxWindow private constructor(
    private val appCtx: Context,
    /** null — окно «присоединилось» к уже открытому другим потоком (своего setenforce 0 не было). */
    private val adb: Adb?,
    private val tag: String,
    /** Enforcing сняли мы. false — присоединились к чужому Permissive: режим вернёт его владелец. */
    private val owed: Boolean
) {
    private val closed = AtomicBoolean(false)

    /**
     * Вернуть Enforcing (идемпотентно, синхронно). Пока в процессе открыто другое окно,
     * Enforcing не возвращаем — его вернёт последнее закрывшееся окно.
     */
    fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        try {
            synchronized(LOCK) {
                active = (active - 1).coerceAtLeast(0)
                // Присоединившееся окно закрывается последним — долг открывшего переходит к нему.
                if (owed) owedByUs = true
                if (active > 0) {
                    Journal.line("$tag: SELinux окно закрыто ($reason), открыто ещё $active — Enforcing вернёт последнее")
                    return
                }
                val owes = owedByUs
                owedByUs = false
                restoreLocked(appCtx, adb, tag, "окно закрыто ($reason)", selfOwed = owes)
            }
        } finally {
            runCatching { adb?.close() }
        }
    }

    /** То же в фоне: не блокировать поток чтения EvoCar. */
    fun closeAsync(reason: String) {
        if (closed.get()) return
        thread(isDaemon = true, name = "selinux-window-close") { close(reason) }
    }

    companion object {
        /** Hold этого процесса в общем реестре ([SelinuxHoldPolicy], docs/SELINUX-HOLD.md). */
        private const val HOLD_TAG = "evodeck"

        /** Итог [releaseVia]: долга нет, Permissive не наш. */
        private const val NOT_OURS = "EVO_SELINUX_NOT_OURS"

        private val myPid: Int by lazy { android.os.Process.myPid() }

        private fun ownLock(): String = SelinuxHoldPolicy.lockPath(HOLD_TAG, myPid)

        /** Окна, открытые в этом процессе (под [LOCK]). Enforcing возвращает последнее. */
        private val LOCK = Any()
        private var active = 0

        /** Одно из уже закрытых окон этого процесса сняло Enforcing, а вернёт последнее (под [LOCK]). */
        private var owedByUs = false

        /** Сколько окон сейчас открыто (для журнала/тестов). */
        fun activeCount(): Int = synchronized(LOCK) { active }

        internal fun resetActiveForTest() = synchronized(LOCK) {
            active = 0
            owedByUs = false
        }

        /** Отложено из-за чужого живого hold — тогда Permissive ожидаем и это не ошибка. */
        internal fun heldByOther(out: String?): Boolean = out.orEmpty().contains(SelinuxHoldPolicy.HOLD_MARK)

        private fun lastLine(s: String?): String =
            AdbRootPolicy.sanitize(s).lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }.orEmpty()

        /**
         * Снять свой hold и по общему реестру решить: вернуть Enforcing или оставить долг
         * живому чужому владельцу. [selfOwed] — Enforcing сняли мы; [force] — Permissive без
         * владельцев (остаток погибшего процесса).
         * Возвращает вывод последней команды (null — ADB не ответил).
         */
        private fun releaseVia(a: Adb, selfOwed: Boolean, force: Boolean, journal: (String) -> Unit): String? {
            val scanOut = runCatching { a.shell(SelinuxHoldPolicy.releaseScanCmd(ownLock(), owed = selfOwed)).output }
                .getOrNull() ?: return null
            val scan = SelinuxHoldPolicy.parseScan(scanOut)
            val v = SelinuxHoldPolicy.decide(selfOwed = selfOwed, deferred = scan.deferred, holds = scan.holds, force = force)
            return when (v.action) {
                // Долга нет: режим не наш, оставляем как есть.
                SelinuxHoldPolicy.Action.NOTHING -> if (scan.enforce == true) "Enforcing" else NOT_OURS
                SelinuxHoldPolicy.Action.DEFER -> {
                    journal("держат ещё: ${v.live.joinToString().take(120)}")
                    runCatching { a.shell(SelinuxHoldPolicy.deferCmd(v)).output }.getOrNull()
                        ?: SelinuxHoldPolicy.HOLD_MARK
                }
                SelinuxHoldPolicy.Action.RESTORE -> runCatching { a.shell(SelinuxHoldPolicy.restoreCmd(v)).output }.getOrNull()
            }
        }

        /**
         * Вернуть Enforcing: сначала по [adb] окна (если есть), при неудаче — по свежему
         * соединению. Вызывать под [LOCK].
         */
        private fun restoreLocked(
            appCtx: Context, adb: Adb?, tag: String, what: String, selfOwed: Boolean, force: Boolean = false
        ) {
            var others = ""
            val note: (String) -> Unit = { others = it }
            var out = adb?.let { a -> releaseVia(a, selfOwed, force, note) }
            var back = SelinuxWindowPolicy.parseEnforce(out?.let { lastLine(it) })
            if (back != true && !heldByOther(out) && out != NOT_OURS) {
                // Соединение окна могло порваться: повтор по свежему, Permissive не оставляем.
                out = runCatching {
                    Adb(appCtx, socketTimeout = 5_000, connectTimeout = 4_000).use { fresh ->
                        fresh.connect()
                        releaseVia(fresh, selfOwed, force, note)
                    }
                }.getOrElse { it.message ?: it.javaClass.simpleName }
                back = SelinuxWindowPolicy.parseEnforce(lastLine(out))
            }
            Journal.line(
                "$tag: SELinux $what: " +
                    when {
                        back == true -> if (selfOwed || force) "Enforcing возвращён" else "режим Enforcing"
                        out == NOT_OURS -> "Permissive был до нас, не трогаем"
                        heldByOther(out) -> "окно держит другой владелец ($others) — Enforcing вернёт последний"
                        back == false -> "НЕ удалось вернуть Enforcing («${AdbRootPolicy.sanitize(out).take(80)}»)"
                        else -> "режим не подтверждён («${AdbRootPolicy.sanitize(out).take(80)}»)"
                    }
            )
        }

        /**
         * Вернуть Enforcing, если процесс погиб посреди окна (например, self-update
         * убил старую версию во время установки) и SELinux остался Permissive.
         * Трогает только Permissive; при Enforcing/недоступном ADB — молча выходит.
         */
        fun restoreIfLeft(ctx: Context, tag: String = "adb") {
            // Пока в процессе открыто окно, Permissive — его, а не «остаток прошлого процесса».
            synchronized(LOCK) {
                if (active > 0) return
                val adb = Adb(ctx, socketTimeout = 5_000, connectTimeout = 4_000)
                try {
                    adb.connect()
                    val before = SelinuxWindowPolicy.parseEnforce(runCatching { adb.shell("getenforce").output }.getOrNull())
                    if (before != false) return
                    // force: долг есть всегда; живой чужой hold (установка, скрипт, демон) —
                    // долг ему (deferred), иначе Enforcing сразу.
                    restoreLocked(ctx.applicationContext ?: ctx, adb, tag, "остался Permissive от прошлого процесса", selfOwed = false, force = true)
                } catch (_: Throwable) {
                } finally {
                    runCatching { adb.close() }
                }
            }
        }

        /**
         * Открыть окно. SELinux уже Permissive — режим не трогаем, но hold берём (без owed): иначе
         * чужой владелец вернул бы Enforcing посреди нашей операции. null — режим не прочитан, квота
         * исчерпана или `setenforce 0` не сработал (причина и подсказка — в журнале).
         * Если в процессе уже открыто окно — новое присоединяется к нему (refcount), и
         * Enforcing вернётся только после закрытия последнего.
         */
        fun open(ctx: Context, tag: String, maxMs: Long = SelinuxWindowPolicy.WINDOW_MS): SelinuxWindow? {
            val app = ctx.applicationContext ?: ctx
            synchronized(LOCK) {
                if (active > 0) {
                    active++
                    Journal.line("$tag: SELinux окно уже открыто другим запуском — присоединились (окон $active)")
                    return startTimer(SelinuxWindow(app, null, tag, owed = false), maxMs)
                }
                val adb = Adb(ctx, socketTimeout = 5_000, connectTimeout = 4_000)
                var keep = false
                // Хоть одна команда setenforce 0 ушла — режим мог смениться, даже если ответ не разобран.
                var touched = false
                var holdTaken = false
                try {
                    adb.connect()
                    // Hold в общем реестре ДО чтения режима и setenforce 0: скрипты/EvoInstall/демон
                    // не вернут Enforcing посреди окна.
                    holdTaken = true // каталог мог создаться и без ответа — снимем в finally
                    val taken = runCatching { adb.shell(SelinuxHoldPolicy.acquireCmd(HOLD_TAG, myPid)).output }
                        .getOrNull().orEmpty()
                    val before = SelinuxWindowPolicy.parseEnforce(lastLine(taken))
                    if (before == null) {
                        Journal.line("$tag: SELinux режим не прочитан — окно не открываю")
                        return null
                    }
                    if ("EVO_HOLD_OK" !in taken) {
                        Journal.line("$tag: SELinux hold в ${SelinuxHoldPolicy.DIR} не взят — окно без межпроцессной защиты")
                    }
                    if (!before) {
                        Journal.line("$tag: SELinux уже Permissive — держим hold ≤ $maxMs мс, режим не меняем")
                        val w = SelinuxWindow(app, adb, tag, owed = false)
                        active = 1
                        keep = true
                        return startTimer(w, maxMs)
                    }
                    if (!SelinuxWindowPolicy.claim(tag, SystemClock.elapsedRealtime())) {
                        Journal.line(
                            "$tag: лимит окон setenforce 0 (${SelinuxWindowPolicy.MAX_WINDOWS} за " +
                                "${SelinuxWindowPolicy.LIMIT_INTERVAL_MS / 60_000} мин) исчерпан"
                        )
                        return null
                    }
                    // owed ДО setenforce 0: умрём посреди окна — долг подберёт следующий владелец.
                    runCatching { adb.shell(SelinuxHoldPolicy.oweCmd(HOLD_TAG, myPid)) }
                    val attempts = listOf("setenforce 0", "su 0 setenforce 0", "su -c 'setenforce 0'")
                    var used = ""
                    var lastOut = ""
                    for (cmd in attempts) {
                        touched = true
                        lastOut = runCatching { adb.shell("$cmd 2>&1; getenforce").output }
                            .getOrElse { it.message ?: it.javaClass.simpleName }
                        if (SelinuxWindowPolicy.parseEnforce(lastLine(lastOut)) == false) {
                            used = cmd
                            break
                        }
                    }
                    if (used.isEmpty()) {
                        Journal.line(
                            "$tag: setenforce 0 НЕ сработал («${AdbRootPolicy.sanitize(lastOut).replace('\n', ' ').take(120)}»); " +
                                AdbRootPolicy.setenforceHint(AdbRootPolicy.lastProps)
                        )
                        return null
                    }
                    Journal.line("$tag: SELinux окно открыто ($used), Permissive ≤ ${maxMs} мс на запуск")
                    val w = SelinuxWindow(app, adb, tag, owed = true)
                    active = 1
                    keep = true
                    return startTimer(w, maxMs)
                } catch (t: Throwable) {
                    Journal.line("$tag: SELinux окно не открыто: ${t.message ?: t.javaClass.simpleName}")
                    return null
                } finally {
                    if (!keep) {
                        // Любой выход без окна после setenforce 0 (в т.ч. неразобранный ответ,
                        // обрыв, исключение) — Enforcing возвращаем по свежему соединению.
                        // restoreLocked снимает и свой hold: иначе живой pid держал бы чужие окна
                        // permissive до MAX_AGE_S. Без setenforce 0 — тоже через него: пока hold
                        // стоял, другой владелец мог закрыться и оставить долг нам.
                        if (touched) {
                            runCatching { restoreLocked(app, null, tag, "окно не открыто, откат", selfOwed = true) }
                        } else if (holdTaken) {
                            runCatching { restoreLocked(app, adb, tag, "окно не открыто, hold снят", selfOwed = false) }
                        }
                        runCatching { adb.close() }
                    }
                }
            }
        }

        private fun startTimer(w: SelinuxWindow, maxMs: Long): SelinuxWindow {
            thread(isDaemon = true, name = "selinux-window-timer") {
                try {
                    Thread.sleep(maxMs)
                } catch (_: InterruptedException) {
                }
                w.close("таймер ${maxMs} мс")
            }
            return w
        }
    }
}
