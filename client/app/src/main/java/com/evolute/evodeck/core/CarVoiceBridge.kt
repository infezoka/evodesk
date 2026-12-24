package com.evolute.evodeck.core

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * «Заглушить голосовые подсказки» (`car_voice_mute`, docs/MUTE-VOICE.md). Тумблер один; что именно молчит, выбрано
 * на экране «Что глушить» ([CarVoicePlan.ITEMS], prefs [KEY_ITEMS]). Фразы Настроек убирает хук
 * `evo-carvoicehook64.so`, автопарковку — помощник `EvoAvmMute` снаружи её процесса. ID машины не пишутся.
 *
 * В списке есть предупреждения безопасности, поэтому тумблер по умолчанию выключен, а без сохранённого выбора
 * действует только [CarVoicePlan.COMFORT]. Не вышло — фразы звучат.
 */
object CarVoiceBridge {

    const val FEATURE_ID = "car_voice_mute"
    const val PREF_KEY = "f_$FEATURE_ID"
    /** Выбранные пункты через пробел. */
    const val KEY_ITEMS = "car_voice_items"
    /** Пункты, которых хук не нашёл в этой сборке Настроек. */
    const val KEY_MISS = "car_voice_miss"
    private const val LOG_MAX = 32 * 1024L
    /** Дашборд пишет тумблер после [set]: всё это время хранитель не должен поднять выключенное. */
    private const val SETTLE_MS = 60_000L
    /** Галочки часто ставят подряд: применяем последний набор. */
    private const val SELECT_PAUSE_MS = 700L

    @Volatile private var lastSetAt = 0L
    private var fails = 0
    private var retryAt = 0L
    private val generation = AtomicInteger()
    private val worker by lazy {
        Executors.newSingleThreadExecutor { Thread(it, "car-voice").apply { isDaemon = true } }
    }

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(MuteVoiceBridge.PREF_FILE, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = prefs(ctx).getBoolean(PREF_KEY, false)

    fun selected(ctx: Context): Set<String> = CarVoicePlan.selection(prefs(ctx).getString(KEY_ITEMS, null))

    fun missing(ctx: Context): Set<String> = CarVoicePlan.parse(prefs(ctx).getString(KEY_MISS, "").orEmpty())

    /**
     * Старт процесса. Первый раз после обновления сохраняет выбор: прежний тумблер был включён — дверь и фары, как и
     * раньше, иначе только комфорт. До первого экрана: дашборд пишет тумблер раньше, чем зовёт [set].
     */
    fun init(ctx: Context) {
        // В `:cluster` тот же файл настроек: второй писатель затёр бы чужие изменения.
        val name = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        if (name != null && name != ctx.packageName) return
        val p = prefs(ctx)
        if (!p.contains(KEY_ITEMS)) save(ctx, CarVoicePlan.migrate(isEnabled(ctx)))
        logSelection(ctx.applicationContext, "start")
    }

    private fun save(ctx: Context, items: Set<String>) {
        prefs(ctx).edit().putString(KEY_ITEMS, CarVoicePlan.format(items)).apply()
    }

    /** Новый выбор с экрана: сохранить и, если тумблер включён, применить. [done] приходит из рабочего потока. */
    fun select(ctx: Context, items: Set<String>, done: (String) -> Unit) {
        val app = ctx.applicationContext
        save(app, items)
        val g = generation.incrementAndGet()
        worker.execute {
            Thread.sleep(SELECT_PAUSE_MS)
            if (g != generation.get()) return@execute
            val note = runCatching { reapply(app) }
                .getOrElse { "Не применено, повторю сам: ${it.message ?: it.javaClass.simpleName}" }
            if (g == generation.get()) done(note)
        }
    }

    /** Под общим замком: если тумблер тем временем выключили, включать обратно нельзя. */
    @Synchronized
    private fun reapply(app: Context): String {
        if (!isEnabled(app)) {
            logSelection(app, "select")
            return "Сохранено. Тумблер выключен, всё звучит"
        }
        return set(app, true) { cmd -> Applier.shell(app, cmd) }
    }

    /** Включить/выключить; отказ — [IOException]. */
    @Synchronized
    fun set(ctx: Context, on: Boolean, shell: (String) -> String): String {
        val app = ctx.applicationContext
        lastSetAt = SystemClock.elapsedRealtime()
        try {
            logSelection(app, if (on) "on" else "off", on)
            val (ok, note) = apply(app, if (on) selected(app) else emptySet(), shell)
            fails = 0
            retryAt = 0L
            if (!ok) throw IOException(note)
            return if (on) note else "голосовые подсказки возвращены"
        } finally {
            lastSetAt = SystemClock.elapsedRealtime()
        }
    }

    /** Проверка хранителя: после перезапуска Настроек хука нет. null — всё на месте. */
    @Synchronized
    fun keep(ctx: Context, shell: (String) -> String): Pair<Boolean, String>? {
        val app = ctx.applicationContext
        val now = SystemClock.elapsedRealtime()
        if (!isEnabled(app) || (lastSetAt > 0L && now - lastSetAt < SETTLE_MS)) return null
        val items = selected(app)
        if (items.isEmpty()) return null
        runCatching { logEvents(app, CarVoicePlan.eventCommands(items).joinToString("\n") { shell(it) }) }
        if (now < retryAt) return null
        val checks = CarVoicePlan.checkCommands(items).map { MuteVoicePlan.parseHelper(shell(it)) }
        // Хук ищет объекты и после ответа на «on»: «недоступно» могло устареть.
        checks.forEach { saveMiss(app, items, it.detail) }
        if (checks.all { it.ok }) return null
        val r = apply(app, items, shell)
        fails = if (r.first) 0 else fails + 1
        retryAt = SystemClock.elapsedRealtime() + MuteVoicePlan.retryMs(fails)
        return r
    }

    /**
     * Привести машину к набору; пустой — вернуть всё. false — выбранное Настроек не заглушено (или, если выбрана
     * только автопарковка, не заглушена она); отказ одной автопарковки остальному не мешает.
     */
    private fun apply(app: Context, items: Set<String>, shell: (String) -> String): Pair<Boolean, String> {
        val avmOn = CarVoicePlan.AVM in items
        val avm = run(app, CarVoicePlan.avmCommand(if (avmOn) "on" else "off"), shell)
        val hookItems = items - CarVoicePlan.AVM
        val hook = run(app, CarVoicePlan.command(if (hookItems.isEmpty()) "off" else "on", hookItems), shell)
        saveMiss(app, hookItems, hook.detail)
        return CarVoicePlan.outcome(items, hook, avm)
    }

    private fun saveMiss(app: Context, asked: Set<String>, detail: String) {
        val old = missing(app)
        val miss = CarVoicePlan.missAfter(old, asked, detail)
        if (miss != old) prefs(app).edit().putString(KEY_MISS, CarVoicePlan.format(miss)).apply()
    }

    private fun run(app: Context, cmd: String, shell: (String) -> String): MuteVoicePlan.HelperReply {
        val r = runCatching { MuteVoicePlan.parseHelper(shell(cmd)) }
            .getOrElse { MuteVoicePlan.HelperReply(false, it.message ?: it.javaClass.simpleName) }
        log(app, "${System.currentTimeMillis()} ${cmd.substringAfterLast('/').removeSuffix(" 2>&1")}: ${if (r.ok) "ok" else "FAIL"} ${r.detail}")
        return r
    }

    private fun logSelection(app: Context, why: String, on: Boolean = isEnabled(app)) {
        val line = CarVoicePlan.describe(on, selected(app), missing(app)) +
            " mute_voice=${if (MuteVoiceBridge.isEnabled(app)) "on" else "off"}"
        log(app, "${System.currentTimeMillis()} $why: $line")
        Journal.line("Голосовые подсказки ($why): $line")
    }

    /** Что было подавлено и что прозвучало; повторно те же строки не пишем. */
    private fun logEvents(app: Context, out: String) {
        val known = runCatching { file(app).readText() }.getOrDefault("")
        (CarVoicePlan.parseEvents(out).map { it.line() } + CarVoicePlan.helperEvents(out))
            .filter { it !in known }.forEach { log(app, it) }
    }

    private fun file(app: Context) = File(app.filesDir, "car-voice.log")

    private fun log(app: Context, msg: String) {
        runCatching {
            val f = file(app)
            if (f.length() > LOG_MAX) f.writeText(f.readText().takeLast((LOG_MAX / 4).toInt()))
            f.appendText("$msg\n")
        }
    }
}

/** Чистая логика [CarVoiceBridge] (JVM-тесты без Android). */
object CarVoicePlan {

    const val SCRIPT = "evo-carvoice-apply.sh"

    const val AVM_SCRIPT = "evo-avmvoice-apply.sh"
    const val LIGHT = "light"
    const val PHONE = "phone"
    const val OTHER = "other"
    const val AVM = "avm"

    /**
     * Пункт экрана «Что глушить». [id] — номер GlobalAdasTts или слово; [safety] — пропустить фразу опасно;
     * [note] — чего ждать от пункта. Номера и имена фраз — docs/MUTE-VOICE.md, «Инвентаризация фраз».
     */
    data class Item(val id: String, val group: String, val title: String, val safety: Boolean, val note: String = "")

    private const val G_DOOR = "Дверь и фары"
    private const val G_CRUISE = "Круиз и перестроение"
    private const val G_SAFETY = "Предупреждения безопасности"
    private const val G_PHONE = "Телефон на зарядке"
    private const val G_AVM = "Автопарковка"
    private const val G_OTHER = "Прочие фразы Настроек"
    private const val UNTESTED = "нужна проверка на машине"

    val ITEMS: List<Item> = listOf(
        Item("4110", G_DOOR, "Не открывайте левую дверь", true, "сзади едет машина"),
        Item("4111", G_DOOR, "Не открывайте правую дверь", true, "сзади едет машина"),
        Item(LIGHT, G_DOOR, "Включите фары", false),
        Item("4106", G_CRUISE, "Круиз с удержанием в полосе включён", false),
        Item("4107", G_CRUISE, "Адаптивный круиз активирован, поиск полос", false),
        Item("4108", G_CRUISE, "Адаптивный круиз активирован", false),
        Item("4113", G_CRUISE, "Смена полосы влево", false),
        Item("4114", G_CRUISE, "Смена полосы вправо", false),
        Item("4104", G_CRUISE, "Круиз с удержанием в полосе завершён", true, "машина больше не рулит сама"),
        Item("4112", G_CRUISE, "Круиз с удержанием в полосе приостановлен", true, "машина больше не рулит сама"),
        Item("4105", G_CRUISE, "Адаптивный круиз отключён", true, "машина больше не держит скорость и дистанцию"),
        Item("4100", G_SAFETY, "Возьмите управление (радар)", true),
        Item("4102", G_SAFETY, "Возьмите управление (камера)", true),
        Item("4103", G_SAFETY, "Возьмите управление (камера, второй сигнал)", true),
        Item("4101", G_SAFETY, "Удержание в полосе отключено, возьмите управление", true),
        Item("4109", G_SAFETY, "Машина приближается сзади", true),
        Item("4115", G_SAFETY, "Машина слева сзади при выезде задом (RCTA)", true),
        Item("4116", G_SAFETY, "Машина справа сзади при выезде задом (RCTA)", true),
        Item(PHONE, G_PHONE, "Телефон ещё заряжается, не забудьте", false, UNTESTED),
        Item(AVM, G_AVM, "«Парковка начата», «отпустите тормоз и руль», «парковка приостановлена»", true,
            "только все три сразу; $UNTESTED"),
        Item(OTHER, G_OTHER, "Фразы, которых нет в этом списке", true, "если они есть в вашей прошивке; $UNTESTED")
    )

    val ALL: Set<String> = ITEMS.map { it.id }.toSet()
    /** «Только комфорт» — безопасные фразы по умолчанию не отмечены, но их можно выбрать вручную. */
    val COMFORT: Set<String> = ITEMS.filterNot { it.safety }.map { it.id }.toSet()

    /** Незнакомые слова отбрасываются. */
    fun parse(s: String): Set<String> = s.split(' ').toSet().let { w -> ALL.filter { it in w }.toSet() }

    fun format(items: Set<String>): String = ALL.filter { it in items }.joinToString(" ")

    /** Пустая строка — осознанно пустой выбор; null — выбора ещё не было. */
    fun selection(saved: String?): Set<String> = if (saved == null) COMFORT else parse(saved)

    fun migrate(oldToggleOn: Boolean): Set<String> = if (oldToggleOn) setOf(LIGHT) else COMFORT

    fun command(cmd: String, items: Set<String> = emptySet()): String {
        require(cmd in setOf("on", "off", "check", "events"))
        require(items.all { it in ALL && it != AVM })
        val args = if (cmd == "on" || cmd == "check") " " + format(items) else ""
        return "sh /data/local/tmp/evodeck/apply/$SCRIPT $cmd$args 2>&1"
    }

    fun avmCommand(cmd: String): String {
        require(cmd in setOf("on", "off", "check", "events"))
        return "sh /data/local/tmp/evodeck/apply/$AVM_SCRIPT $cmd 2>&1"
    }

    fun checkCommands(items: Set<String>): List<String> = buildList {
        if ((items - AVM).isNotEmpty()) add(command("check", items - AVM))
        if (AVM in items) add(avmCommand("check"))
    }

    fun eventCommands(items: Set<String>): List<String> =
        listOf(command("events")) + if (AVM in items) listOf(avmCommand("events")) else emptyList()

    /** «… miss=4113,phone» из ответа скрипта, «-» — есть все; без этих сведений и о незапрошенных остаётся прежнее. */
    fun missAfter(old: Set<String>, asked: Set<String>, detail: String): Set<String> {
        val word = Regex("""\bmiss=(\S+)""").find(detail)?.groupValues?.get(1)
        if (word == null || word == "?") return old
        val now = parse(word.replace(',', ' '))
        return (old - asked) + (now intersect asked)
    }

    /** Этап из ответа загрузчика (`native/inject/EvoInject.c`, `INJECT_FAIL stage=…`) словами. */
    private val STAGES = mapOf(
        "lib" to "в процессе Настроек не нашлась системная библиотека, сам процесс не тронут",
        "attach" to "к процессу Настроек не удалось подключиться, сам процесс не тронут",
        "regs" to "не прочитано состояние процесса Настроек",
        "path" to "не удалось записать в память Настроек",
        "call" to "вызов внутри Настроек не выполнился",
        "dlopen" to "Настройки не смогли открыть библиотеку",
        "died" to "процесс Настроек завершился во время загрузки",
        "timeout" to "загрузка не уложилась в отведённое время",
        "check" to "загрузчик ответил «готово», но библиотеки в процессе нет",
        "unknown" to "загрузчик не назвал причину"
    )
    private val STAGE = Regex("""\bstage=(\w+)""")

    /**
     * Повторно в тот же процесс Настроек помощник не ставится (второй раз опасен), поэтому после неудачи каждый
     * следующий щелчок тумблером — тот же отказ. 25.12.2026 так вышло пять раз подряд, помогла перезагрузка.
     */
    internal fun explain(detail: String): String {
        val why = STAGE.find(detail)?.let { STAGES[it.groupValues[1]] }
        val text = when {
            "already tried" in detail ->
                "в этот запуск машины уже не получилось" + (why?.let { ": $it" } ?: "") + "; повтор сработает после перезагрузки ГУ"
            "host is starting" in detail -> "Настройки машины только что запустились, включите ещё раз через полминуты"
            else -> why ?: return detail
        }
        return "$text ($detail)"
    }

    /** Итог для тумблера: false — его нельзя показывать включённым. */
    fun outcome(items: Set<String>, hook: MuteVoicePlan.HelperReply, avm: MuteVoicePlan.HelperReply): Pair<Boolean, String> {
        val hookItems = items - AVM
        if (items.isEmpty()) {
            val bad = listOf(hook, avm).firstOrNull { !it.ok }
            return if (bad == null) true to "ничего не выбрано, всё звучит" else false to "вернуть звук не вышло: ${bad.detail}"
        }
        if (hookItems.isNotEmpty() && !hook.ok) return false to "фразы звучат: ${explain(hook.detail)}"
        if (hookItems.isEmpty() && !avm.ok) return false to "автопарковка звучит: ${avm.detail}"
        val miss = missAfter(emptySet(), hookItems, hook.detail)
        val done = hookItems.size - miss.size + if (AVM in items && avm.ok) 1 else 0
        return true to buildString {
            append("заглушено пунктов: $done из ${items.size}")
            if (miss.isNotEmpty()) append("; нет в этой прошивке: ${format(miss)}")
            if (AVM in items && !avm.ok) append("; автопарковка звучит: ${avm.detail}")
        }
    }

    fun describe(on: Boolean, items: Set<String>, miss: Set<String>): String =
        "master=${if (on) "on" else "off"} selected=[${format(items)}] unselected=[${format(ALL - items)}] missing=[${format(miss)}]"

    /** Строки самих помощников: телефон (хук) и автопарковка, в logcat их нет. */
    fun helperEvents(out: String): List<String> = out.lineSequence().map { it.trim() }.mapNotNull {
        when {
            it.startsWith("HOOK ") -> it.removePrefix("HOOK ") + " — подавлено"
            it.startsWith("AVM ") -> it.removePrefix("AVM ") + if (" MISS " in it) " — прозвучало" else ""
            else -> null
        }
    }.toList()

    /** Фраза Настроек: [id] — номер GlobalAdasTts или `light`, [spoken] — дошла ли до плеера (null — неизвестно). */
    data class Event(val time: String, val id: String, val what: String, val spoken: Boolean?) {
        fun line(): String = "$time $id $what — " + when (spoken) {
            true -> "прозвучало"
            false -> "подавлено"
            null -> "не ясно"
        }
    }

    private val LINE = Regex("""^(\d\d-\d\d (\d\d):(\d\d):(\d\d)\.(\d{3})) \w/Settings-(\w+)\s*\(\s*\d+\): (.*)$""")
    private val DISPATCH = Regex("""^doDispatch: action = (ADS_SPEAK_\w+) data = (\d+)$""")
    /** Между номером фразы и `try speak` — один вызов, запас на загруженный ГУ. */
    private const val SPEAK_WINDOW_MS = 1_500L
    /** Штатная задержка «включите свет» — 3 с (EnergyGlobalUi.playNightLightOpenAudio). */
    private const val LIGHT_WINDOW_MS = 5_000L

    private class Row(val time: String, val ms: Long, val tag: String, val msg: String)

    /**
     * Строки logcat (`-v time`) → фразы. Подавленная видна по запросу без продолжения: `doDispatch … data = 4110`
     * без `try speak`. Слишком свежие (продолжения ещё могло не быть) пропускаем: возьмёт следующая проверка.
     */
    fun parseEvents(out: String): List<Event> {
        val rows = out.lineSequence().mapNotNull { l ->
            LINE.find(l.trim())?.groupValues?.let { g ->
                Row(g[1], ((g[2].toLong() * 60 + g[3].toLong()) * 60 + g[4].toLong()) * 1000 + g[5].toLong(), g[6], g[7])
            }
        }.toList()
        val res = ArrayList<Event>()
        val end = rows.lastOrNull()?.ms ?: 0L
        for ((i, r) in rows.withIndex()) {
            fun next(windowMs: Long, hit: (Row) -> Boolean) =
                rows.asSequence().drop(i + 1).takeWhile { it.ms - r.ms in 0..windowMs }.firstOrNull(hit)
            val d = if (r.tag == "AdasTts") DISPATCH.find(r.msg) else null
            if (d != null && d.groupValues[2] != "0") {
                // Ближайший `try speak` до следующего запроса — ответ именно на этот.
                val n = next(SPEAK_WINDOW_MS) { it.tag == "GlobalAdasTts" && it.msg.startsWith("try speak") || DISPATCH.matches(it.msg) }
                if (n != null || end - r.ms !in 0 until SPEAK_WINDOW_MS) {
                    res += Event(r.time, d.groupValues[2], d.groupValues[1], n?.tag == "GlobalAdasTts")
                }
            } else if (r.tag == "EnergyGlobalUi" && r.msg == "playNightLightOpenAudio") {
                val n = next(LIGHT_WINDOW_MS) { it.tag == "EnergyGlobalUi" && it.msg != r.msg }
                // «can not play» — Настройки сами передумали: свет уже включили.
                if (n != null || end - r.ms !in 0 until LIGHT_WINDOW_MS) res += Event(r.time, "light", "open_light", if (n == null) false else if (n.msg.startsWith("can not play")) null else true)
            }
        }
        return res
    }
}
