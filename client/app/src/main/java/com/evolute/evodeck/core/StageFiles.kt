package com.evolute.evodeck.core

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException

/**
 * Раскладка ассетов `assets/evodeck` в `/data/local/tmp/evodeck`: что должно лежать, что лежит на самом деле и замена негодного.
 *
 * 28.12.2026 в 20:02 обновление встало, и через 12 с ГУ перезагрузилось посреди раскладки. Копии в `cacheDir`, записанные без fsync, остались
 * нулевыми, новая раскладка взяла их как готовые (у сжатых ассетов `openFd` не даёт длины) и разнесла 17 пустых скриптов, а метка `.stage`
 * закрепила их до следующего обновления. Поэтому:
 *
 * - эталон — сам APK: размер и sha256 считаются с ассета, постоянных копий в кэше нет;
 * - метке не верим: размеры сверяются при каждом обращении, sha256 — при старте процесса и раз в [FULL_EVERY_MS];
 * - файл проверяется во временном имени и только потом занимает место; `.stage` пишется, когда целы все;
 * - перекладывается лишь негодное: каталоги не пустеют, прерванная раскладка продолжается с того же места.
 *
 * Без Android всё, кроме [expected].
 */
internal object StageFiles {
    const val BASE = "/data/local/tmp/evodeck"
    const val STAMP = ".stage"
    const val FULL_EVERY_MS = 30 * 60_000L
    /** Сколько ждать раскладку в другом процессе, если у вызова нет своего срока. */
    const val LOCK_WAIT_MS = 150_000L
    private const val END = "EVO_STAGE_END"
    private const val TMP = ".evo-tmp"
    /** Локальные копии: `stage_…` прежних версий и свои `stage_put_…`, брошенные убитым процессом. */
    private const val LOCAL = "stage_"

    data class Item(val asset: String, val path: String, val mode: Int, val size: Long, val sha: String)

    enum class State(val text: String) { OK("цел"), EMPTY("пуст"), MISSING("нет"), DIFFERENT("не совпал") }

    /** Файлы разложить не удалось; сбой связи — обычное [IOException]. */
    class Broken(message: String) : IOException(message)

    @Volatile private var known: List<Item>? = null
    @Volatile private var app: Context? = null

    /** Для пакета логов: сверка идёт и там, где раскладки в этом процессе ещё не было. */
    fun attach(ctx: Context) {
        app = ctx.applicationContext
    }

    /** Эталон из APK. В живом процессе APK не меняется. */
    fun expected(ctx: Context): List<Item> = known ?: run {
        val names = ctx.assets.list("evodeck") ?: emptyArray()
        plan(names.toList()) { n -> ctx.assets.open("evodeck/$n").use { it.readBytes() } }.also { known = it }
    }

    fun plan(names: List<String>, read: (String) -> ByteArray): List<Item> {
        val items = names.flatMap { name ->
            val to = targets(name)
            if (to.isEmpty()) return@flatMap emptyList<Item>()
            val bytes = read(name)
            if (bytes.isEmpty()) throw Broken("в APK пустой ассет $name")
            val sha = EvoDex.sha256(bytes)
            to.map { (path, mode) -> Item(name, path, mode, bytes.size.toLong(), sha) }
        }
        if (items.isEmpty()) throw Broken("в APK нет ассетов evodeck")
        return items
    }

    private const val RUN = 0b111101101
    private const val READ = 0b110100100

    fun targets(name: String): List<Pair<String, Int>> = when {
        name.endsWith(".sh") -> listOf("apply/$name" to RUN)
        name.endsWith(".dex") || name.endsWith(".json") -> listOf("apply/$name" to READ, "agents/$name" to READ)
        name.endsWith(".tsv") -> listOf("apply/$name" to READ)
        name.endsWith(".so") -> listOf("bin/$name" to READ)
        // В APK имя с префиксом evo (общее правило ассетов), на устройстве модуль
        // должен лежать под своим именем: em_insmod ищет kmod/<modname>.ko.
        name.endsWith(".ko") -> listOf("kmod/${name.removePrefix("evo-")}" to READ)
        name == "evo-inject32" || name == "evo-inject64" -> listOf("bin/$name" to RUN)
        name == "evo-modeswitch" -> listOf("bin/$name" to RUN)
        name == "evo-modeswitch-config.bin" -> listOf("apply/$name" to READ)
        else -> emptyList()
    }

    // ---------------------------------------------------------------- что лежит

    data class Report(val stamp: String, val states: Map<String, State>) {
        val bad: Map<String, State> get() = states.filterValues { it != State.OK }

        /** «целых 24, пустых 17, нет 0, не совпало 0; пуст: apply/evo-common.sh, …». */
        fun summary(): String {
            fun n(s: State) = states.values.count { it == s }
            val names = listOf(State.EMPTY, State.MISSING, State.DIFFERENT).mapNotNull { s ->
                states.filterValues { it == s }.keys.takeIf { it.isNotEmpty() }?.let { "${s.text}: ${it.joinToString(", ")}" }
            }
            return "целых ${n(State.OK)}, пустых ${n(State.EMPTY)}, нет ${n(State.MISSING)}, не совпало ${n(State.DIFFERENT)}" +
                names.joinToString("") { "; $it" }
        }
    }

    /** Одна команда: каталоги, метка, размеры и, если [full], sha256. */
    fun lookCommand(items: List<Item>, full: Boolean, base: String = BASE): String {
        val files = items.joinToString(" ") { it.path }
        return "mkdir -p $base/bin $base/agents $base/apply $base/kmod $base/run $base/logs 2>/dev/null; chmod 755 $base 2>/dev/null; " +
            "chmod 777 $base/run $base/logs 2>/dev/null; if cd $base 2>/dev/null; then echo \"S|\$(cat $STAMP 2>/dev/null)\"; " +
            "stat -c 'Z|%s|%n' $files 2>/dev/null; " +
            (if (full) "sha256sum $files 2>/dev/null; " else "") + "fi; echo $END"
    }

    private val SHA_LINE = Regex("([0-9a-f]{64})\\s+\\*?(\\S+)")

    /** null — ответ оборван: это не «файлов нет». */
    fun parse(output: String, items: List<Item>, full: Boolean): Report? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.lastOrNull() != END) return null
        val sizes = lines.filter { it.startsWith("Z|") }.map { it.split('|') }.filter { it.size == 3 }.associate { it[2] to it[1].toLongOrNull() }
        val shas = lines.mapNotNull { SHA_LINE.matchEntire(it)?.destructured }.associate { (sha, path) -> path to sha }
        // sha256sum не ответил ни про один файл — его нет в прошивке, остаётся размер. Промолчал про один — файл не читается.
        val bySha = full && shas.isNotEmpty()
        val states = items.associate { i ->
            i.path to when {
                sizes[i.path] == null -> State.MISSING
                sizes[i.path] == 0L -> State.EMPTY
                sizes[i.path] != i.size || bySha && shas[i.path] != i.sha -> State.DIFFERENT
                else -> State.OK
            }
        }
        return Report(lines.firstOrNull { it.startsWith("S|") }?.substring(2)?.trim().orEmpty(), states)
    }

    // ---------------------------------------------------------------- раскладка

    /** Связь с машиной; обрыв — исключение. [push] возвращает null или причину отказа. */
    interface Io {
        fun shell(cmd: String): ShellResult
        fun push(local: File, remote: String, mode: Int): String?
    }

    /**
     * Привести машину к [items]. Всё цело — одна команда на чтение и никаких блокировок. [locked] — исключить других, на время записи;
     * [upgrade] — перед раскладкой новой версии (остановить старые скрипты). Не вышло — исключение, [note] — строки в журнал.
     */
    fun ensure(
        stamp: String,
        items: List<Item>,
        full: Boolean,
        io: Io,
        read: (String) -> ByteArray,
        cache: File,
        deadline: Deadline = Deadline.NONE,
        locked: (() -> Unit) -> Unit = { it() },
        upgrade: () -> Unit = {},
        note: (String) -> Unit = {},
        base: String = BASE
    ) {
        fun look(full: Boolean): Report =
            parse(io.shell(lookCommand(items, full, base)).output, items, full) ?: throw IOException("ассеты не проверены: ответ машины оборван")
        fun Report.good() = this.stamp == stamp && bad.isEmpty()

        if (look(full).good()) return
        locked {
            // Пока ждали, раскладку мог закончить другой процесс.
            val was = look(true)
            if (was.good()) return@locked
            // Метки нет, пока не проверены все файлы.
            io.shell("rm -f $base/$STAMP")
            cleanLocal(cache)
            if (was.stamp != stamp) {
                upgrade()
                io.shell(purgeCommand(items, base))
            }
            val failed = LinkedHashMap<String, String>()
            for (i in items) if (i.path in was.bad) {
                if (deadline.expired) throw IOException("раскладка ассетов не успела за отведённое время, продолжу со следующего обращения")
                put(i, read(i.asset), io, cache, base)?.let { failed[i.path] = it }
            }
            val now = look(true)
            if (now.bad.isNotEmpty()) {
                throw Broken("ассеты НЕ разложены — ${now.summary()}" + failed.entries.firstOrNull()?.let { "; ${it.key}: ${it.value}" }.orEmpty())
            }
            val done = io.shell(stampCommand(stamp, items, base)).output.trim()
            if (done.lines().lastOrNull()?.trim() != stamp) throw Broken("ассеты разложены, но метка $STAMP не записана: ${done.takeLast(80)}")
            note(
                if (was.stamp == stamp) "ассеты были повреждены при верной метке (${was.summary()}) — восстановлены, все ${items.size} целы"
                else "ассеты разложены: заменено ${was.bad.size}, все ${items.size} целы"
            )
        }
    }

    /** null — файл на месте и проверен, иначе причина. */
    private fun put(i: Item, bytes: ByteArray, io: Io, cache: File, base: String): String? {
        if (bytes.size.toLong() != i.size) return "ассет прочитан не целиком: ${bytes.size} Б из ${i.size}"
        // Своя копия на каждую передачу: общую с постоянным именем обрезали перезагрузка и соседний процесс.
        val local = File.createTempFile("${LOCAL}put_", ".tmp", cache)
        try {
            local.outputStream().use { it.write(bytes) }
            if (EvoDex.sha256(local) != i.sha) return "копия в кэше EvoDeck записана с ошибкой (нет места?)"
            val tmp = "$base/${i.path}$TMP.${java.lang.Long.toHexString(System.nanoTime())}"
            io.push(local, tmp, i.mode)?.let { why ->
                io.shell("rm -f $tmp")
                return "ADB не передал файл: $why"
            }
            val r = io.shell(placeCommand(i, tmp, base))
            return if (r.exitCode == 0) null else r.output.trim().replace('\n', ' ').take(120).ifEmpty { "не заменить файл, код ${r.exitCode}" }
        } finally {
            local.delete()
        }
    }

    /** Проверить переданное и только тогда заменить: работающий скрипт дочитает прежний файл. */
    fun placeCommand(i: Item, tmp: String, base: String = BASE): String =
        "h=\$(sha256sum $tmp 2>/dev/null | cut -c1-64); s=\$(stat -c %s $tmp 2>/dev/null); " +
            "if [ \"\$s\" = ${i.size} ] && { [ -z \"\$h\" ] || [ \"\$h\" = ${i.sha} ]; }; then " +
            "chmod ${Integer.toOctalString(i.mode)} $tmp && mv -f $tmp $base/${i.path} && exit 0; echo \"не заменить файл\"; " +
            "else echo \"передан с ошибкой: \${s:-0} Б из ${i.size}\"; fi; rm -f $tmp; exit 1"

    /** Файлы прошлых версий; состояние (`status-*`, `killed`, флаги диагностики) и чужие свежие временные остаются. */
    fun purgeCommand(items: List<Item>, base: String = BASE): String =
        "keep=' ${items.joinToString(" ") { it.path }} '; for f in $base/apply/* $base/agents/* $base/bin/*; do [ -e \"\$f\" ] || continue; " +
            "r=\${f#$base/}; case \"\$keep\" in *\" \$r \"*) continue ;; esac; " +
            "case \"\$r\" in apply/status-*|apply/killed|apply/sysrq-on|apply/early-suspend|*$TMP*) ;; *) rm -rf \"\$f\" ;; esac; done 2>/dev/null; " +
            "find $base/apply $base/agents $base/bin -name '*$TMP*' -mtime +0 -exec rm -f {} + 2>/dev/null; " +
            "keepk=' ${items.filter { it.path.startsWith("kmod/") }.joinToString(" ") { it.path }} '; for f in $base/kmod/*; do [ -e \"\$f\" ] || continue; " +
            "r=\${f#$base/}; case \"\$keepk\" in *\" \$r \"*) continue ;; esac; rm -rf \"\$f\"; done 2>/dev/null; " +
            "chmod 755 $base/apply $base/agents $base/bin $base/kmod 2>/dev/null; true"

    /** Сначала данные на диск, потом метка: иначе перезагрузка оставит метку при пустых файлах. */
    fun stampCommand(stamp: String, items: List<Item>, base: String = BASE): String =
        "cd $base || exit 1; timeout 6 fsync ${items.joinToString(" ") { it.path }} >/dev/null 2>&1 || timeout 6 sync >/dev/null 2>&1; " +
            "printf '%s' '$stamp' > $STAMP$TMP && chmod 666 $STAMP$TMP && mv -f $STAMP$TMP $STAMP; cat $STAMP"

    private fun cleanLocal(cache: File) {
        runCatching { cache.listFiles()?.forEach { if (it.name.startsWith(LOCAL)) it.deleteRecursively() } }
    }

    /**
     * Раскладывает один процесс приложения: `main`, `:cluster` и `:guard` делят каталог на машине. Замок снимает сама ОС, когда процесс умер.
     * Звать под замком своего процесса: второй канал того же файла снял бы и первый. Файл замка недоступен — работаем без него, замена
     * файлов и так атомарна.
     */
    fun acrossProcesses(file: File, deadline: Deadline, block: () -> Unit) {
        val ch = runCatching { RandomAccessFile(file, "rw").channel }.getOrNull() ?: return block()
        ch.use {
            val until = deadline.within(LOCK_WAIT_MS)
            while (true) {
                val lock = try {
                    ch.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                } catch (_: IOException) {
                    return block()
                }
                if (lock != null) return block()
                if (!until.pause(200)) throw IOException("stage: ассеты раскладывает другой процесс EvoDeck, не дождались")
            }
        }
    }

    // ---------------------------------------------------------------- пакет логов

    /** Сводка по разделу `=== evodeck files` (`sha12 путь`): что цело, пусто и чего нет. */
    fun explain(raw: String): String {
        val ctx = app ?: return "=== ассеты\nне сверены: EvoDeck ещё не запустился\n"
        return "=== ассеты\n" + (runCatching { compare(raw, expected(ctx)) }.getOrElse { "не сверены: ${it.message ?: it.javaClass.simpleName}" }) + "\n"
    }

    private val EMPTY_SHA = EvoDex.sha256(ByteArray(0)).take(12)

    fun compare(raw: String, items: List<Item>): String {
        val lines = raw.lines().map { it.trim() }
        val at = lines.indexOf("=== evodeck files")
        // Следующий раздел начался — значит, этот дочитан.
        val end = if (at < 0) -1 else (at + 1 until lines.size).firstOrNull { lines[it].startsWith("=== ") } ?: -1
        if (end < 0) return "не сверены: раздел «evodeck files» не дочитан"
        val seen = lines.subList(at + 1, end).map { it.split(Regex("\\s+")) }.filter { it.size == 2 }.associate { it[1].removePrefix("*") to it[0] }
        return Report("", items.associate { i ->
            i.path to when (seen[i.path]) {
                null -> State.MISSING
                i.sha.take(12) -> State.OK
                EMPTY_SHA -> State.EMPTY
                else -> State.DIFFERENT
            }
        }).summary()
    }
}
