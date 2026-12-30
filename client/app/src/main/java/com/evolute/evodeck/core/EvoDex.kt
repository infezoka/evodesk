package com.evolute.evodeck.core

import android.content.Context
import com.evolute.evodeck.BuildConfig
import java.io.File
import java.security.MessageDigest

/**
 * Обновление root-моста `EvoCar` на устройстве.
 *
 * Раньше dex копировался только если файла не было, поэтому после обновления
 * приложения на устройстве оставался старый EvoCar без новых команд. Теперь
 * рядом с dex лежит маркер версии: при изменении ассета или versionCode файл
 * перезакладывается.
 *
 * Почему не одним `push` поверх: `EvoDex.ensure` зовут из нескольких потоков и
 * процессов сразу после загрузки (поток сигналов, совместимость, обучение,
 * установщик). Общий файл в `cacheDir` и общий `evo.dex` на устройстве при
 * одновременной записи обрезались до нуля, а маркер новой версии уже стоял —
 * после этого `EvoCar` падал с `ClassNotFoundException`, и EvoDeck оставался без
 * сигналов (пустые «Статистика» и температура ОЖ) до ручного вмешательства.
 * Теперь локальная копия уникальна, на устройство кладётся во временный файл,
 * проверяется по размеру и sha256 и только потом атомарно заменяет `evo.dex`;
 * маркер пишется последним. Совпавший маркер без целого файла (размер или sha256
 * не тот) считается повреждением и перекладывается.
 *
 * `false` — запускать `app_process` с этим dex нельзя: он упадёт с кодом 134. Причина
 * отказа и починка повреждённого файла — в `journal.log`, строки `evo.dex: …`. При старте EvoDeck файл проверяет
 * [EvoDexGuard], не дожидаясь первого запуска.
 */
object EvoDex {
    const val DIR = "/data/local/tmp/evodeck"
    const val DEX = "$DIR/evo.dex"
    private const val MARKER = "$DIR/evo.dex.version"
    private val LOCK = Any()
    private val log = Log { Journal.line(it) }

    /** [refused] получает причину, если ответ — `false`. */
    fun ensure(ctx: Context, adb: Adb, refused: (String) -> Unit = {}): Boolean = prepare(ctx, adb)?.also(refused) == null

    /** То же, но отказ — готовой фразой для человека; null — [what] можно запускать. */
    fun refusal(ctx: Context, adb: Adb, what: String = "EvoCar"): String? = prepare(ctx, adb)?.let { refused(what, it) }

    internal fun refused(what: String, why: String): String = "evo.dex не готов, $what не запускаю: $why"

    /** Отказы запуска в `journal.log` для тех, кто сам ошибку туда не пишет. */
    internal val refusals = Refusals { Journal.line(it) }

    /** Одна и та же причина у одного и того же [note] — один раз и дальше каждый [Log.EVERY]-й повтор; удача сбрасывает счёт. */
    internal class Refusals(private val out: (String) -> Unit) {
        private val seen = HashMap<String, Pair<String, Int>>()

        /** [why] null — запуск разрешён. */
        @Synchronized
        fun note(who: String, why: String?) {
            if (why == null) {
                seen.remove(who)
                return
            }
            val n = seen[who]?.takeIf { it.first == why }?.second?.plus(1) ?: 1
            seen[who] = why to n
            if (n == 1 || n % Log.EVERY == 0) out("$who: $why" + if (n > 1) " (повтор $n)" else "")
        }
    }

    /**
     * Та же проверка для команды, которая уходит в чужом shell одной строкой: истина, если [DEX] не пуст и sha256 совпадает с маркером.
     * Нет `sha256sum` — хватит размера.
     */
    internal const val SHELL_OK = "{ [ -s $DEX ] && { h=\$(sha256sum $DEX 2>/dev/null | cut -c1-64); [ -z \"\$h\" ] || " +
        "case \"\$(cat $MARKER 2>/dev/null)\" in \"\$h\"-*) ;; *) false ;; esac; }; }"

    /** Цел ли файл на машине сейчас; ничего не чинит. Не удалось спросить — считаем целым. */
    fun intact(ctx: Context, adb: Adb): Boolean = runCatching {
        val asset = ctx.assets.open("evodeck/evo.dex").use { it.readBytes() }
        verified({ cmd -> adb.shell(cmd) }, DEX, asset.size.toLong(), sha256(asset))
    }.getOrDefault(true)

    /** То же, что [ensure], но с причиной отказа для пользователя; null — готов. */
    fun prepare(ctx: Context, adb: Adb): String? = synchronized(LOCK) {
        var why = ""
        var pushError: String? = null
        val ok = runCatching {
            val local = File.createTempFile("evo", ".dex", ctx.cacheDir)
            try {
                ctx.assets.open("evodeck/evo.dex").use { input ->
                    local.outputStream().use { output -> input.copyTo(output) }
                }
                val sha = sha256(local)
                val marker = "$sha-${BuildConfig.VERSION_CODE}"
                sync(
                    local, marker, sha, { cmd -> adb.shell(cmd) },
                    { file, remote, mode -> adb.pushError(file, remote, mode).also { pushError = it } == null },
                    { why = it }
                )
            } finally {
                local.delete()
            }
        }.getOrElse { t ->
            why = "ошибка: ${t.message ?: t.javaClass.simpleName}"
            false
        }
        val text = listOfNotNull(why.ifEmpty { null }, pushError?.takeIf { !ok }).joinToString(": ")
        log.result(ok, text)
        if (ok) null else text.ifEmpty { "evo.dex не подтверждён" }
    }

    /**
     * Строки журнала о раскладке. Повторы идут раз в несколько секунд, поэтому одна и та же причина пишется один раз и
     * дальше каждый [EVERY]-й отказ; удача после отказов — всегда.
     */
    internal class Log(private val out: (String) -> Unit) {
        private var fails = 0
        private var last = ""

        fun result(ok: Boolean, note: String) {
            val text = note.replace('\n', ' ').take(200)
            if (ok) {
                if (text.isNotEmpty() || fails > 0) {
                    out("evo.dex: " + text.ifEmpty { "на месте" } + if (fails > 0) " (после отказов: $fails)" else "")
                }
                fails = 0
                last = ""
                return
            }
            fails++
            if (text != last || fails % EVERY == 0) out("evo.dex: НЕ разложен, попытка $fails — ${text.ifEmpty { "причина неизвестна" }}")
            last = text
        }

        companion object {
            const val EVERY = 20
        }
    }

    /**
     * Чистая часть [ensure] (проверяется JVM-тестом): [shell] и [push] — ADB.
     * Возвращает true, только когда на устройстве лежит файл нужного размера и
     * sha256 и маркер соответствует ему. [note] — что починено или на каком шаге отказ.
     */
    internal fun sync(
        local: File,
        marker: String,
        sha: String,
        shell: (String) -> ShellResult,
        push: (File, String, Int) -> Boolean,
        note: (String) -> Unit = {}
    ): Boolean {
        val size = local.length()
        if (size <= 0L) {
            note("в APK пустой evo.dex")
            return false
        }
        shell("mkdir -p $DIR")
        val same = currentMarker(shell) == marker
        if (same && verified(shell, DEX, size, sha)) return true
        // Маркер верный, а файл нет — это поломка, а не обновление: в журнале она должна быть видна.
        val was = if (!same) "" else when (val had = remoteSize(shell, DEX)) {
            size -> "файл был повреждён (размер верный, sha256 чужой), "
            else -> "файл был повреждён (${had ?: "нет"} Б вместо $size), "
        }
        val token = "${java.lang.Long.toHexString(System.nanoTime())}-${Thread.currentThread().id}"
        val tmp = "$DEX.tmp.$token"
        val tmpMarker = "$MARKER.tmp.$token"
        val pushed = runCatching { push(local, tmp, 0b110100100) }.getOrDefault(false)
        if (!pushed) {
            shell("rm -f $tmp")
            note("${was}ADB не передал файл")
            return false
        }
        shell("chmod 644 $tmp")
        if (!verified(shell, tmp, size, sha)) {
            val got = remoteSize(shell, tmp)
            shell("rm -f $tmp")
            note(was + if (got == size) "передан с ошибкой: не сошёлся sha256" else "передан не целиком: ${got ?: 0} Б из $size")
            return false
        }
        val moved = shell("mv -f $tmp $DEX")
        if (moved.exitCode != 0) {
            shell("rm -f $tmp")
            note("${was}не заменить $DEX: ${moved.output.trim().take(100)}")
            return false
        }
        shell("chmod 644 $DEX")
        shell("printf '%s\\n' '$marker' > $tmpMarker && mv -f $tmpMarker $MARKER")
        val ok = currentMarker(shell) == marker && remoteSize(shell, DEX) == size
        if (!ok) shell("rm -f $tmpMarker $tmp")
        note(was + if (ok) "${if (same) "переложен" else "разложен"}, $size Б" else "после замены не записан маркер или изменился размер")
        return ok
    }

    private fun currentMarker(shell: (String) -> ShellResult): String =
        runCatching { shell("cat $MARKER 2>/dev/null").output.trim() }.getOrDefault("")

    private fun remoteSize(shell: (String) -> ShellResult, path: String): Long? =
        runCatching { shell("wc -c < $path 2>/dev/null").output.trim().toLongOrNull() }.getOrNull()

    /**
     * Размер обязателен; sha256 сверяем, если он есть в прошивке (127 — команды нет, хватит размера). Файл не прочитался — он не подтверждён, а
     * обрыв ADB — это исключение: раньше и то и другое сходило за «цел».
     */
    private fun verified(shell: (String) -> ShellResult, path: String, size: Long, sha: String): Boolean {
        if (remoteSize(shell, path) != size) return false
        val r = shell("sha256sum $path 2>/dev/null")
        if (r.exitCode != 0) return r.exitCode == 127
        val got = r.output.trim().substringBefore(' ').lowercase()
        return if (Regex("[0-9a-f]{64}").matches(got)) got == sha else true
    }

    internal fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    internal fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
