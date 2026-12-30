package com.evolute.evodeck.core.compat

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.evolute.evodeck.BuildConfig
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.DeviceDiag
import com.evolute.evodeck.core.EvoDex
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.SelinuxWindow
import com.evolute.evodeck.core.SelinuxWindowPolicy
import com.evolute.evodeck.core.ShellResult
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.learn.LearnSync
import com.evolute.evodeck.core.learn.LearnedStore
import com.evolute.evodeck.core.power.PowerGate
import dalvik.system.PathClassLoader
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/** Файлы профиля в `files/`; все попадают в пакет логов. Без Android. */
class CompatStore(private val dir: File) {

    private fun f(name: String) = File(dir, name)
    private fun read(name: String): String = runCatching { f(name).readText() }.getOrDefault("")

    /** Через временный файл: обрыв питания не оставит половину профиля. */
    private fun write(name: String, text: String) {
        val tmp = f("$name.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f(name))) {
            f(name).writeText(text)
            tmp.delete()
        }
    }

    fun profile(): CompatProfile? = CompatProfile.parse(read(PROFILE))
    fun save(p: CompatProfile) = write(PROFILE, p.toText())
    fun names(): Map<String, String> = PropTables.parseNames(read(NAMES))
    fun oldNames(): Map<String, String> = PropTables.parseNames(read(NAMES_PREV))
    fun saveProps(d: PropDump) = write(PROPS, PropTables.props(d.access))
    /** Номер → доступ, все свойства этой прошивки; пусто — список ещё не читали. */
    fun access(): Map<String, Int> = PropTables.parseProps(read(PROPS))

    /** Свойства, которые пропали и появились относительно прошлой прошивки. null — сравнить не с чем. */
    fun propsDiff(): Pair<Set<String>, Set<String>>? {
        val old = PropTables.parseProps(read(PROPS_PREV)).keys
        val now = PropTables.parseProps(read(PROPS)).keys
        return if (old.isEmpty() || now.isEmpty()) null else (old - now) to (now - old)
    }

    /**
     * Сверка при старте. Прошивка та же — сохранённый профиль. Другая — таблицы прошлой уходят в
     * `*.prev.txt`, профиль начинается заново. Второе значение — строки журнала.
     */
    fun sync(fw: Firmware, app: String, loadNames: () -> Map<String, String>): Pair<CompatProfile, List<String>> {
        val old = profile()
        if (old != null && old.firmware.key == fw.key && old.probedAt > 0L) {
            val same = if (old.app == app) old else old.copy(app = app).also(::save)
            return same to listOf("прошивка прежняя, профиль ${fw.key}: свойств ${old.propCount}, недоступно функций ${old.problems.size}")
        }
        val log = ArrayList<String>()
        val changes = old?.let { fw.changesFrom(it.firmware) }.orEmpty()
        if (changes.isNotEmpty()) {
            // Пустая таблица прошлую не затирает: она — единственный источник старых имён.
            if (f(NAMES).length() > 0) write(NAMES_PREV, read(NAMES))
            if (f(PROPS).length() > 0) write(PROPS_PREV, read(PROPS))
            f(PROPS).delete()
            log += "прошивка изменилась, проверяю заново: ${changes.joinToString("; ")}"
        } else {
            log += "профиль прошивки ${fw.key}: ${fw.fingerprint}, пакетов ${fw.packages.size}"
        }
        val names = runCatching(loadNames).getOrDefault(emptyMap())
        if (names.isEmpty()) {
            // Та же прошивка, но APK сейчас не прочитан — прежняя таблица верна, не теряем её.
            if (changes.isNotEmpty()) f(NAMES).delete()
            log += "таблица имён свойств в прошивке не найдена"
        } else {
            write(NAMES, PropTables.names(names))
            val ours = CompatCatalog.SIGNALS.map { it.id }.toSet()
            val base = oldNames() + CompatCatalog.NAMES
            val moved = PropTables.moved(base.filterKeys { it in ours }, names)
            log += "имён свойств ${names.size}" +
                if (moved.isEmpty()) ", наши ID на месте" else ", сменили ID: ${moved.joinToString("; ")}"
        }
        return CompatProfile(fw, app).also(::save) to log
    }

    /** Итог чтения списка свойств: профиль сохранён, второе значение — строки журнала. */
    fun apply(p: CompatProfile, dump: PropDump, live: Set<String>, now: Long): Pair<CompatProfile, List<String>> {
        saveProps(dump)
        write(VALUES, PropTables.values(dump, names()))
        val res = SignalCheck.all(dump, live, oldNames(), names())
        val names = names()
        val next = p.copy(probedAt = now, propCount = dump.access.size, error = "",
            states = res.associate { it.need.id to (it.state to it.detail) })
        save(next)
        val log = arrayListOf(
            "свойств ${dump.access.size}, наших ${res.size}: " +
                res.groupingBy { it.state }.eachCount().entries.sortedBy { it.key }.joinToString { "${it.key.label} ${it.value}" }
        )
        // Таблица не от этой машины (в APK их бывает несколько) перевела бы чтение на чужие номера.
        if (names.size >= CarLayout.MIN_TABLE) {
            val hit = names.keys.count { it in dump.access }
            if (hit < names.size * TABLE_FIT) log += "таблица имён не сходится со списком свойств: есть $hit из ${names.size}, номера под вопросом"
        }
        next.problems.forEach { log += "недоступно — $it" }
        propsDiff()?.let { (gone, added) ->
            if (gone.isNotEmpty() || added.isNotEmpty()) log += "против прошлой прошивки: пропало ${gone.size}, появилось ${added.size}"
        }
        return next to log
    }

    /** Имена, нужные хукам, в APK этой прошивки; один раз на [CompatProfile.firmware] и версию EvoDeck. */
    fun symbols(p: CompatProfile, wanted: List<Pair<String, List<String>>>, find: (String, List<String>) -> Set<String>?): List<String>? {
        val head = "${p.firmware.key} ${p.app}"
        if (read(SYMBOLS).lineSequence().firstOrNull() == head) return null
        val lost = ArrayList<String>()
        val text = StringBuilder(head).append('\n')
        for ((pkg, names) in wanted) {
            val r = runCatching { find(pkg, names) }
            val got = r.getOrNull()
            text.append("=== $pkg\n")
            if (got == null) {
                text.append("не прочитан: ${r.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName } ?: "dex в APK нет"}\n")
                continue
            }
            names.forEach { text.append(if (it in got) "есть $it\n" else "НЕТ $it\n") }
            (names - got).takeIf { it.isNotEmpty() }?.let { lost += "$pkg: нет ${it.joinToString(" ")}" }
        }
        write(SYMBOLS, text.toString())
        return lost
    }

    fun fail(p: CompatProfile, why: String): CompatProfile = p.copy(error = why.take(200)).also(::save)

    companion object {
        /** На 251231 и 260717 в списке свойств есть 99 % таблицы. */
        private const val TABLE_FIT = 0.9
        const val PROFILE = "compat-profile.txt"
        const val NAMES = "compat-names.txt"
        const val NAMES_PREV = "compat-names.prev.txt"
        const val PROPS = "compat-props.txt"
        const val VALUES = "compat-values.txt"
        const val SYMBOLS = "compat-symbols.txt"
        const val PROPS_PREV = "compat-props.prev.txt"
    }
}

/**
 * Проверка прошивки (docs/FIRMWARE-COMPAT.md). При старте процесса — сборка, версии пакетов и таблица
 * имён свойств (без ADB); один раз на прошивку — `EvoCar dump` после того, как рабочий поток ожил.
 * Только чтение. SELinux-окно — то же, что у рабочего потока: ≤ 3 с на запуск и лишь после отказа
 * binder (23.12.2026: на машине тестера при Enforcing EvoCar падает с DeadObjectException всегда).
 */
object CompatRuntime {

    private val started = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    private const val DUMP_TIMEOUT_S = 25
    private const val FRESH_MS = 60_000L
    /**
     * Паузы перед попытками. После двух проверка раньше прекращалась до перезапуска процесса, и сбой первых минут
     * оставлял машину без списка свойств на весь день.
     */
    internal val AUTO_PAUSES_MIN = longArrayOf(1, 5, 15, 30, 60)

    private val _profile = MutableStateFlow<CompatProfile?>(null)
    val profile: StateFlow<CompatProfile?> = _profile

    @Volatile private var live: Set<String> = emptySet()
    @Volatile private var appCtx: Context? = null
    @Volatile private var probedAtMs = 0L

    /** Основной процесс; повторный вызов — no-op. */
    fun start(ctx: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        appCtx = app
        LearnSync.start(app)
        thread(name = "evodeck-compat", isDaemon = true, priority = Thread.MIN_PRIORITY) {
            runCatching {
                val p = ensure(app)
                CompatStore(app.filesDir).symbols(p, DeviceDiag.HOST_SYMBOLS) { pkg, names ->
                    DexStrings.find(app.packageManager.getApplicationInfo(pkg, 0).sourceDir, names)
                }?.forEach { Journal.line("compat: в прошивке не найдено — $it") }
            }.onFailure { Journal.err("compat", it) }
            // Рабочего потока может не быть вовсе (23.12.2026: после обновления главный экран не открывали).
            runCatching { autoProbe(app) }.onFailure { Journal.err("compat", it) }
        }
    }

    @Synchronized
    private fun ensure(app: Context): CompatProfile {
        _profile.value?.let { return it }
        val (p, log) = CompatStore(app.filesDir).sync(readFirmware(app), APP) { loadNames(app) }
        log.forEach { Journal.line("compat: $it") }
        val names = CompatStore(app.filesDir).names()
        WriteGate.onNames(names)
        runCatching { LearnedStore(app.filesDir).installShared(LearnedStore.BUNDLED, p.firmware, bundledLearned(app)) }
            .onSuccess { if (it > 0) Journal.line("compat: привязок действий из сборки: $it") }
            .onFailure { Journal.err("compat: привязки из сборки", it) }
        reloadIds(app)
        // Список свойств прошлого запуска: на той же прошивке он верен.
        if (p.probedAt > 0L) WriteGate.onProps(p.presentIds, CompatStore(app.filesDir).access().keys)
        runCatching { com.evolute.evodeck.core.learn.LearnedCommands.refreshZone(app) }.onFailure { Journal.err("compat", it) }
        _profile.value = p
        return p
    }

    /** Перечитать таблицу имён и выученные привязки; номера сменились — поток переподключится. */
    fun reloadIds(app: Context) {
        if (CarIds.load(app.filesDir)) VehicleGateway.onIdsChanged()
    }

    /** Файлы `learned-actions-*.json`, проверенные разработчиком и вложенные в сборку; обычно их нет. */
    private fun bundledLearned(app: Context): List<String> =
        app.assets.list(LearnedStore.ASSETS).orEmpty().filter { it.startsWith(LearnedStore.PREFIX) && it.endsWith(".json") }
            .map { n -> app.assets.open("${LearnedStore.ASSETS}/$n").bufferedReader().use { it.readText() } }

    /** Из VehicleGateway, когда поток отработал первые кадры: [ids] — сигналы со значением. */
    fun onLive(ids: Set<String>) {
        live = ids
        WriteGate.onLive(ids, ids.mapNotNullTo(HashSet(), CarIds.current::actual))
    }

    private fun autoProbe(app: Context) {
        for (pause in AUTO_PAUSES_MIN) {
            if (ensure(app).probedAt != 0L) return
            // После загрузки ГУ перегружено: app_process не успевает в 3 с SELinux-окна.
            Thread.sleep(pause * 60_000L)
            runBlocking {
                PowerGate.screenOnFlow.first { it }
                if (ensure(app).probedAt == 0L) probe(app)
            }
        }
    }

    /**
     * Свежий снимок свойств перед сбором логов: shell-команды пакета при Enforcing CarService не видят.
     * Не вышло — в пакет пойдёт прошлый снимок и причина в профиле.
     */
    fun refreshForLogs() {
        val app = appCtx ?: return
        if (SystemClock.elapsedRealtime() - probedAtMs < FRESH_MS && probedAtMs > 0L) return
        runCatching { runBlocking { probe(app) } }
    }

    /** Прочитать список свойств машины и обновить профиль. */
    suspend fun probe(ctx: Context): Result<CompatProfile> = withContext(Dispatchers.IO) {
        if (!busy.compareAndSet(false, true)) return@withContext Result.failure(IllegalStateException("проверка уже идёт"))
        val app = ctx.applicationContext
        val store = CompatStore(app.filesDir)
        try {
            val base = ensure(app)
            runCatching {
                val ours = CompatCatalog.SIGNALS.map { it.id }.toSet()
                val known = ours + ours.mapNotNull(CarIds.current::actual)
                val (next, log) = store.apply(base, PropDump.parse(dump(app), known), live, System.currentTimeMillis())
                log.forEach { Journal.line("compat: $it") }
                WriteGate.onProps(next.presentIds, store.access().keys)
                // Без таблицы имён раскладку видно только по списку свойств: он появился сейчас.
                reloadIds(app)
                probedAtMs = SystemClock.elapsedRealtime()
                _profile.value = next
                next
            }.onFailure { t ->
                val why = t.message ?: t.javaClass.simpleName
                Journal.line("compat: список свойств не прочитан — ${why.take(200)}")
                WriteGate.onPropsFailed()
                // Прежний удачный результат ошибкой не затираем, только помечаем.
                runCatching { _profile.value = store.fail(base, why) }
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            busy.set(false)
        }
    }

    /** Вывод `EvoCar dump` для обучения действиям. Только чтение; профиль и [WriteGate] не меняет. */
    suspend fun snapshot(ctx: Context): Result<String> = query(ctx, "dump")

    /** Одно свойство: строка `EVOCAR_VALUE`. [area] — зона. */
    suspend fun readOne(ctx: Context, id: String, area: Int): Result<String> {
        require(Regex("0x[0-9a-f]{8}").matches(id))
        return query(ctx, "get $id $area")
    }

    private suspend fun query(ctx: Context, args: String): Result<String> = withContext(Dispatchers.IO) {
        if (!busy.compareAndSet(false, true)) return@withContext Result.failure(IllegalStateException("машина ещё читается (проверка прошивки или прошлый снимок), повторите через полминуты"))
        try {
            runCatching { dump(ctx.applicationContext, args) }
        } finally {
            busy.set(false)
        }
    }

    private const val WINDOW_TAG = "compat"

    /** Квота окон Permissive исчерпана — сказать об этом и о сроке; null — дело не в квоте. */
    internal fun quotaNote(waitMs: Long): String? = if (waitMs <= 0L) null else
        "на этот час чтений достаточно: каждое ненадолго снимает защиту SELinux. Повторите через ${(waitMs + 59_999L) / 60_000L} мин"

    private fun dump(app: Context, args: String = "dump"): String {
        var adb = connected(app)
        var reconnected = false
        try {
            EvoDex.refusal(app, adb)?.let { error(it) }
            fun run(): ShellResult {
                val cmd = "export CLASSPATH=${EvoDex.DEX}; timeout -s KILL $DUMP_TIMEOUT_S app_process /system/bin EvoCar $args 2>&1"
                return try {
                    adb.shell(cmd)
                } catch (e: IOException) {
                    if (reconnected) throw e
                    reconnected = true
                    Journal.line("compat: ADB оборвался посреди чтения (${(e.message ?: e.javaClass.simpleName).take(80)}), подключаюсь заново")
                    runCatching { adb.close() }
                    adb = connected(app)
                    adb.shell(cmd)
                }
            }
            return CarDump.read(
                full = args == "dump",
                run = ::run,
                repairDex = { EvoDex.ensure(app, adb) },
                viaWindow = {
                    // Окно нужно только на получение binder: дальше чтение идёт и при Enforcing, как у потока.
                    val window = SelinuxWindow.open(app, WINDOW_TAG)
                    // Без окна чтение снова упрётся в SELinux: вместо «remote process probably died» — причина и срок.
                    if (window == null) quotaNote(SelinuxWindowPolicy.waitMs(WINDOW_TAG, SystemClock.elapsedRealtime()))?.let { error(it) }
                    try { run() } finally { runCatching { window?.close("compat") } }
                },
                log = { Journal.line("compat: $it") }
            )
        } finally {
            runCatching { adb.close() }
        }
    }

    private fun connected(app: Context): Adb {
        val adb = Adb(app, socketTimeout = 60_000)
        try {
            adb.connect()
        } catch (t: Throwable) {
            runCatching { adb.close() }
            throw t
        }
        runCatching { adb.ensureRoot(Deadline.after(8_000L)) }
        return adb
    }

    /** Приписка к `device-compat` в пакете логов. */
    internal fun diagNote(raw: String): String = CarDump.note(raw, WriteGate.describe(), _profile.value?.error.orEmpty())

    private val APP = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

    /** Прошивка, которая стоит сейчас; профиль в файле может быть ещё от прошлой. */
    internal fun readFirmware(ctx: Context): Firmware {
        val pm = ctx.packageManager
        val packages = LinkedHashMap<String, String>()
        for (p in Firmware.PACKAGES) {
            try {
                val i = pm.getPackageInfo(p, 0)
                @Suppress("DEPRECATION")
                val code = if (Build.VERSION.SDK_INT >= 28) i.longVersionCode else i.versionCode.toLong()
                packages[p] = "${i.versionName ?: "?"} ($code)"
            } catch (_: PackageManager.NameNotFoundException) {
                // Нет в прошивке — тоже признак: в профиле пакета не будет.
            }
        }
        return Firmware(Build.FINGERPRINT, packages)
    }

    private val TABLE_CLASSES = listOf("V1_0", "V1_1", "V2_0").map { "vendor.ts.automotive.vehicle.$it.VendorProperty" }
    private val TABLE_PACKAGES = listOf("com.seres.publicadapter", "com.seres.hvac")

    /** Таблица имён свойств лежит в APK адаптера: класс из одних констант, читаем поля. */
    private fun loadNames(ctx: Context): Map<String, String> {
        for (p in TABLE_PACKAGES) {
            val apk = runCatching { ctx.packageManager.getApplicationInfo(p, 0).sourceDir }.getOrNull() ?: continue
            val loader = PathClassLoader(apk, ClassLoader.getSystemClassLoader().parent)
            for (c in TABLE_CLASSES) {
                val cls = try {
                    Class.forName(c, false, loader)
                } catch (_: ClassNotFoundException) {
                    continue
                } catch (e: LinkageError) {
                    Journal.line("compat: $p $c: ${e.javaClass.simpleName}")
                    continue
                }
                VendorTable.read(cls).takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        return emptyMap()
    }
}

/** `static int` поля класса с ID вендорских свойств → «ID → имя». */
object VendorTable {
    fun read(cls: Class<*>): Map<String, String> {
        val out = LinkedHashMap<String, java.util.TreeSet<String>>()
        for (f in cls.declaredFields) {
            if (!java.lang.reflect.Modifier.isStatic(f.modifiers) || f.type != Int::class.javaPrimitiveType) continue
            val v = runCatching { f.isAccessible = true; f.getInt(null) }.getOrNull() ?: continue
            // 0x2……… — вендорская группа VehicleProperty; служебные константы не нужны.
            if (v ushr 28 == 2) out.getOrPut("0x" + Integer.toHexString(v)) { java.util.TreeSet() }.add(f.name)
        }
        return out.mapValues { it.value.joinToString(PropTables.ALIAS.toString()) }
    }
}
