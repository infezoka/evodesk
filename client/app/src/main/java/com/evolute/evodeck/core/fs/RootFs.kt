package com.evolute.evodeck.core.fs

import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.ShellResult
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Файловая система ГУ для встроенного файлового менеджера: только чтение, только root-shell.
 *
 * Зачем отдельный слой: на этой прошивке нет DocumentsUI, а `ACTION_OPEN_DOCUMENT` открывает
 * альбом/галерею. Поэтому список каталогов читаем через ADB (`find`/`stat`/`ls`), а
 * приложение не просит MANAGE_EXTERNAL_STORAGE и не ходит в MediaStore.
 *
 * Контракт:
 *  - [roots] — точки входа: сначала USB-накопители, затем внутренняя память;
 *  - [list] — содержимое каталога, ошибки типизированы через [FsError];
 *  - [parseMounts] / [parseStat] / [sort] / [normalize] — чистые функции для тестов.
 *
 * Безопасность v1: никаких `rm`, записи, копирования и `su -c`. Только чтение списка.
 */
object RootFs {

    /** Внутренняя память ГУ: сюда всегда можно вернуться, даже если флешку вынули. */
    const val INTERNAL = "/storage/emulated/0"
    const val INTERNAL_LABEL = "Внутренняя память"

    /** Защита UI от гигантских каталогов (флешка на 64 ГБ с фото). */
    const val MAX_ENTRIES = 5000

    data class Root(val label: String, val path: String, val removable: Boolean)

    data class Entry(
        val name: String,
        val path: String,
        val dir: Boolean,
        val size: Long,
        val mtimeSec: Long,
        val mode: String = ""
    )

    sealed class FsError(message: String) : Exception(message) {
        class Denied(path: String) : FsError("нет доступа: $path")
        class NotFound(path: String) : FsError("не найдено: $path")
        class Unmounted(path: String) : FsError("накопитель отключён: $path")
        class AdbDown(message: String) : FsError(message)
    }

    /** Типы файловых систем накопителей (vfat/exfat — флешки, fuse/sdcardfs — эмуляция). */
    private val STORAGE_FS = setOf(
        "vfat", "exfat", "texfat", "ntfs", "ntfs3", "tntfs", "fuseblk", "sdcardfs"
    )

    /** Псевдокаталоги Android: не показываем их как отдельные накопители. */
    private val SKIP_SEGMENTS = setOf("emulated", "self", "sdcard0")

    /** Разрешённые корни: всё остальное (в т.ч. /data) отсекает [normalize]. */
    private val ALLOWED_PREFIXES = listOf("/storage/", "/mnt/media_rw/", "/sdcard")

    // ---------------------------------------------------------------- roots

    /**
     * Точки входа для экрана: USB-накопители из `/proc/mounts`, затем внутренняя память.
     *
     * @throws FsError.AdbDown если ADB недоступен (нет соединения/не поднят).
     */
    fun roots(adb: Adb): List<Root> {
        val res = shell(adb, "cat /proc/mounts 2>/dev/null")
        val external = LinkedHashMap<String, Root>()
        for (r in parseMounts(res.output)) {
            val prev = external[r.path]
            if (prev == null) external[r.path] = r
        }

        // /proc/mounts иногда отдаёт только emulated (или вовсе пуст) — добираем по каталогам.
        val probed = if (external.isEmpty()) probeStorage(adb) else emptyList()
        for (r in probed) if (r.path !in external) external[r.path] = r

        val list = external.values.toMutableList()
        if (list.none { it.path == INTERNAL }) {
            list += Root(INTERNAL_LABEL, INTERNAL, false)
        }
        // Сначала флешки — с них обычно ставят APK; внутренняя память последней.
        return list.filter { it.removable } + list.filter { !it.removable }
    }

    /**
     * Разбор `/proc/mounts`: строки `<device> <mountpoint> <fstype> <opts> 0 0`.
     * Один и тот же том бывает смонтирован дважды (`/mnt/media_rw/XXXX` и `/storage/XXXX`) —
     * оставляем путь под `/storage/`, он привычнее Android-приложениям.
     */
    fun parseMounts(text: String): List<Root> {
        val byId = LinkedHashMap<String, Root>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            // Пробелы в mountpoint закодированы как \040, поэтому split по ' ' безопасен.
            val parts = line.split(' ')
            if (parts.size < 3) continue
            val mount = unescape(parts[1])
            val fstype = parts[2].lowercase(Locale.ROOT)
            if (!isStorageFs(fstype)) continue

            val prefix = when {
                mount.startsWith("/mnt/media_rw/") -> "/mnt/media_rw/"
                mount.startsWith("/storage/") -> "/storage/"
                else -> ""
            }
            if (prefix.isEmpty()) continue
            val rest = mount.removePrefix(prefix).trim('/')
            if (rest.isEmpty()) continue
            val segs = rest.split('/')
            if (segs.any { it.lowercase(Locale.ROOT) in SKIP_SEGMENTS }) continue

            val id = segs.last()
            val candidate = Root("USB $id", "$prefix$rest", true)
            val prev = byId[id]
            // Предпочитаем /storage/... — его видит и shell, и Android-приложения.
            if (prev == null || (!prev.path.startsWith("/storage/") && candidate.path.startsWith("/storage/"))) {
                byId[id] = candidate
            }
        }
        return byId.values.toList()
    }

    private fun isStorageFs(fstype: String): Boolean =
        fstype in STORAGE_FS || fstype == "fuse" || fstype.startsWith("fuse.")

    /**
     * Резерв, если `/proc/mounts` ничего полезного не дал: смотрим каталоги `/storage`
     * и `/mnt/media_rw`. Только чтение, только существующие каталоги.
     */
    private fun probeStorage(adb: Adb): List<Root> {
        val found = ArrayList<Root>()
        for (base in listOf("/storage", "/mnt/media_rw")) {
            val out = runCatching { adb.shell("ls -1 $base 2>/dev/null").output }.getOrDefault("")
            for (name in out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
                if (name.lowercase(Locale.ROOT) in SKIP_SEGMENTS) continue
                val path = "$base/$name"
                if (found.any { it.path.endsWith("/$name") }) continue
                val isDir = runCatching {
                    adb.shell("test -d ${quote(path)} && echo __dir__ 2>/dev/null").output.contains("__dir__")
                }.getOrDefault(false)
                if (isDir) found += Root("USB $name", path, true)
            }
        }
        return found
    }

    // ----------------------------------------------------------------- list

    /**
     * Содержимое каталога: папки сверху, затем файлы, внутри — по имени без регистра.
     *
     * Основная команда — `find -mindepth 1 -maxdepth 1 -exec stat -c '%F|%s|%Y|%n' {} +`.
     * Если toybox её не осилил (или каталог пуст), пробуем `ls -la`.
     *
     * @throws FsError.Denied    пути нет в белом списке или каталог не читается;
     * @throws FsError.NotFound  каталога нет;
     * @throws FsError.Unmounted флешку вынули;
     * @throws FsError.AdbDown   нет связи с ADB.
     */
    fun list(adb: Adb, dir: String): List<Entry> {
        val path = normalize(dir) ?: throw FsError.Denied(dir)

        val find = shell(
            adb,
            "find ${quote(path)} -mindepth 1 -maxdepth 1 -exec stat -c '%F|%s|%Y|%n' {} + 2>/dev/null"
        )
        val direct = parseStat(find.output)
        if (direct.isNotEmpty()) return sort(direct).take(MAX_ENTRIES)
        // Разобрать не удалось — только теперь ищем текст ошибки (чтобы имя файла
        // вида «not found.txt» не превращалось в NotFound).
        classify(path, find.output)

        // toybox: `find -exec … +` может быть не поддержан — тогда ls -la.
        val ls = shell(adb, "ls -la ${quote(path)} 2>/dev/null")
        val fromLs = parseLs(ls.output, path)
        if (fromLs.isNotEmpty()) return sort(fromLs).take(MAX_ENTRIES)
        classify(path, ls.output)

        // Пусто. Отличаем «каталога нет» и «нет прав» от реально пустой папки.
        // stderr не глушим: у отключённой флешки test печатает «Transport endpoint is not connected».
        val probe = shell(adb, "test -d ${quote(path)} && echo __dir__")
        classify(path, probe.output)
        if (!probe.output.contains("__dir__")) throw FsError.NotFound(path)
        // Код `find` здесь не показатель: toybox мог не поддержать `-exec +`.
        // Пустую папку отличаем по успешному `ls` и подтверждённому `test -d`.
        if (ls.exitCode != 0) throw FsError.Denied(path)
        return emptyList()
    }

    /** Разбор вывода `stat -c '%F|%s|%Y|%n'`: %F бывает «regular file» с пробелом. */
    fun parseStat(text: String): List<Entry> {
        val out = ArrayList<Entry>()
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (line.isBlank()) continue
            // limit = 4: имя файла может содержать '|', всё после 3-го разделителя — имя.
            val parts = line.split('|', limit = 4)
            if (parts.size < 4) continue
            val kind = parts[0].trim()
            val full = parts[3].trim()
            if (full.isEmpty()) continue
            val name = full.substringAfterLast('/')
            if (name.isEmpty() || name == "." || name == "..") continue
            out += Entry(
                name = name,
                path = full,
                dir = kind.contains("directory", ignoreCase = true),
                size = parts[1].trim().toLongOrNull() ?: 0L,
                mtimeSec = parts[2].trim().toLongOrNull() ?: 0L
            )
        }
        return out
    }

    /** Сортировка: папки сверху, затем по имени без учёта регистра, затем точное имя. */
    fun sort(entries: List<Entry>): List<Entry> = entries.sortedWith(
        compareBy<Entry> { if (it.dir) 0 else 1 }
            .thenBy { it.name.lowercase(Locale.ROOT) }
            .thenBy { it.name }
    )

    // ------------------------------------------------------------ normalize

    /**
     * Приводит путь к каноничному виду и проверяет белый список корней.
     * `null` — путь недопустим (относительный, с `..`, вне /storage и /mnt/media_rw).
     */
    fun normalize(dir: String): String? {
        val raw = dir.trim()
        if (raw.isEmpty() || raw.length > 1024) return null
        if (!raw.startsWith("/")) return null
        // Управляющие символы в имени каталога — почти наверняка попытка инъекции.
        if (raw.any { it == '\u0000' || it == '\n' || it == '\r' }) return null

        val segs = ArrayList<String>()
        for (seg in raw.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> return null
                else -> segs += seg
            }
        }
        if (segs.isEmpty()) return null
        val path = "/" + segs.joinToString("/")
        val allowed = ALLOWED_PREFIXES.any { pref ->
            if (pref.endsWith("/")) path.startsWith(pref) && path.length > pref.length
            else path == pref || path.startsWith("$pref/")
        }
        return if (allowed) path else null
    }

    // --------------------------------------------------------------- ls -la

    /** Строка `ls -la`: права, ссылки, владелец, группа, размер, дата, имя. */
    private val LS_RE = Regex("""^([dl-][rwxsStT-]{9}[+@.]?)\s+\d+\s+\S+\s+\S+\s+(\d+)\s+(.+)$""")
    private val LS_ISO = Regex("""^(\d{4}-\d{2}-\d{2})\s+(\d{2}:\d{2}(?::\d{2})?)\s+(.*)$""")
    private val LS_MON_TIME = Regex("""^([A-Za-z]{3})\s+(\d{1,2})\s+(\d{2}:\d{2})\s+(.*)$""")
    private val LS_MON_YEAR = Regex("""^([A-Za-z]{3})\s+(\d{1,2})\s+(\d{4})\s+(.*)$""")

    private fun parseLs(text: String, base: String): List<Entry> {
        val out = ArrayList<Entry>()
        for (raw in text.lineSequence()) {
            val m = LS_RE.matchEntire(raw.trimEnd('\r')) ?: continue
            val mode = m.groupValues[1]
            val size = m.groupValues[2].toLongOrNull() ?: 0L
            val rest = m.groupValues[3]
            val (mtime, name) = splitLsDate(rest) ?: (0L to rest)
            if (name.isBlank() || name == "." || name == "..") continue
            val full = if (name.startsWith("/")) name else "$base/$name"
            out += Entry(name, full, mode.startsWith("d"), size, mtime, mode)
        }
        return out
    }

    /**
     * `ls -la` печатает дату в одном из трёх видов:
     * `2026-12-09 10:00`, `Dec 09 10:00` (текущий год) или `Dec 09  2025`.
     */
    private fun splitLsDate(rest: String): Pair<Long, String>? {
        LS_ISO.matchEntire(rest)?.let { m ->
            val text = "${m.groupValues[1]} ${m.groupValues[2]}"
            val fmt = if (m.groupValues[2].length > 5) "yyyy-MM-dd HH:mm:ss" else "yyyy-MM-dd HH:mm"
            return parseDate(text, fmt) to m.groupValues[3]
        }
        LS_MON_TIME.matchEntire(rest)?.let { m ->
            val text = "${m.groupValues[1]} ${m.groupValues[2]} ${m.groupValues[3]} ${currentYear()}"
            return parseDate(text, "MMM d H:mm yyyy") to m.groupValues[4]
        }
        LS_MON_YEAR.matchEntire(rest)?.let { m ->
            val text = "${m.groupValues[1]} ${m.groupValues[2]} ${m.groupValues[3]}"
            return parseDate(text, "MMM d yyyy") to m.groupValues[4]
        }
        return null
    }

    private fun parseDate(text: String, pattern: String): Long = runCatching {
        SimpleDateFormat(pattern, Locale.US).parse(text)?.time?.div(1000L) ?: 0L
    }.getOrDefault(0L)

    private fun currentYear(): Int = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)

    // ------------------------------------------------------------- служебное

    /** Ошибки монтирования/доступа, которые видны в stdout даже с подавленным stderr. */
    private fun classify(path: String, text: String) {
        val t = text.lowercase(Locale.ROOT)
        when {
            t.contains("transport endpoint is not connected") || t.contains("not mounted") ->
                throw FsError.Unmounted(path)
            t.contains("no such file") || t.contains("not found") -> throw FsError.NotFound(path)
            t.contains("permission denied") -> throw FsError.Denied(path)
        }
    }

    /** Единая точка выхода в shell: любые сбои транспорта — это [FsError.AdbDown]. */
    private fun shell(adb: Adb, cmd: String): ShellResult = try {
        adb.shell(cmd)
    } catch (e: FsError) {
        throw e
    } catch (t: Throwable) {
        throw FsError.AdbDown("ADB недоступен: ${t.message ?: "нет связи"}")
    }

    /** Экранирование для shell: одиночный апостроф внутри строки. */
    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** `/proc/mounts` кодирует пробелы и служебные байты восьмеричными escape-последовательностями. */
    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 3 < s.length) {
                val oct = s.substring(i + 1, i + 4)
                if (oct.length == 3 && oct.all { it in '0'..'7' }) {
                    out.append(oct.toInt(8).toChar())
                    i += 4
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}
