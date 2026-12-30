package com.evolute.evodeck.core

import android.app.Application
import android.content.Context
import android.os.Build
import com.evolute.evodeck.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Проверка `evo.dex` при старте EvoDeck и перед сбором логов, не дожидаясь, пока на нём упадёт `EvoCar` (`exit 134`).
 *
 * На машине три копии: [EvoDex.DEX] (поток сигналов, установщик) и две от `AdbShell.stage` — `agents/` (климат, кнопки руля, звук, AVAS) и
 * `apply/`. Две последние после раскладки никто не перечитывал: метка `.stage` верная, а файл может быть пуст.
 *
 * - Только основной процесс и один раз за его жизнь. `:cluster` и `:guard` не дублируют: перед `EvoCar` каждый процесс и так сверяет файл
 *   сам, а одновременная раскладка безопасна (свой временный файл и атомарная замена).
 * - Целый файл — одна команда на чтение, без root и без строк в журнале. Root просим, только когда есть что чинить.
 * - Своё соединение с короткими сроками; ADB сам не поднимаем — это дело `BootReceiver` и хранителя.
 * - Никому не сообщает «dex готов»: `VehicleGateway` проверяет файл сам.
 */
object EvoDexGuard {

    enum class Outcome { OK, REPAIRED, NO_ADB, FAILED }

    /** Копия на машине; [size] null — файла нет, [sha] пуст — посчитать не удалось. */
    data class Copy(val size: Long?, val sha: String)

    data class Report(val marker: String, val stage: String, val copies: Map<String, Copy>)

    /** Что должно лежать на машине. */
    data class Want(val size: Long, val sha: String, val versionCode: Int) {
        val marker: String get() = "$sha-$versionCode"
    }

    internal const val MAIN = "evo.dex"
    internal val STAGED = listOf("agents/evo.dex", "apply/evo.dex")
    private const val END = "EVO_DEX_END"

    private const val START_DELAY_MS = 1_500L
    private const val CONNECT_TIMEOUT_MS = 2_000
    /** Сколько ждать одного ответа: зависший adbd не держит ни эту проверку, ни очередь к раскладке. */
    private const val SOCKET_TIMEOUT_MS = 8_000
    private const val ROOT_BUDGET_MS = 8_000L

    private val started = AtomicBoolean(false)
    @Volatile private var appCtx: Context? = null

    /** Идемпотентно и сразу возвращается. */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        val process = if (Build.VERSION.SDK_INT >= 28) runCatching { Application.getProcessName() }.getOrNull() else null
        if (!isMain(process, app.packageName)) return
        appCtx = app
        StageFiles.attach(app)
        if (!started.compareAndSet(false, true)) return
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            delay(START_DELAY_MS)
            val retry = Retry()
            while (true) {
                val outcome = runCatching { pass(app).first }.getOrDefault(Outcome.FAILED)
                val pause = retry.next(outcome)
                if (pause == null) {
                    retry.gaveUp?.let { runCatching { Journal.attach(app) }; Journal.line("evo.dex: $it") }
                    break
                }
                delay(pause)
            }
        }
    }

    internal fun isMain(process: String?, pkg: String): Boolean = process == null || process == pkg

    /** Для пакета логов: что лежало на машине до починки и чем она кончилась. null — [start] в этом процессе не было. */
    fun refreshForLogs(): String? {
        val app = appCtx ?: return null
        return runCatching {
            val (outcome, seen) = pass(app)
            "$seen\nитог: " + when (outcome) {
                Outcome.OK -> "все копии целы"
                Outcome.REPAIRED -> "восстановлено"
                Outcome.NO_ADB -> "не проверено, ADB не отвечает"
                Outcome.FAILED -> "НЕ восстановлено, причина — в journal.log, строки «evo.dex:»"
            }
        }.getOrElse { "ошибка проверки: ${it.message ?: it.javaClass.simpleName}" }
    }

    private fun pass(app: Context): Pair<Outcome, String> {
        val asset = app.assets.open("evodeck/evo.dex").use { it.readBytes() }
        val want = Want(asset.size.toLong(), EvoDex.sha256(asset), BuildConfig.VERSION_CODE)
        Adb(app, socketTimeout = SOCKET_TIMEOUT_MS, connectTimeout = CONNECT_TIMEOUT_MS).use { adb ->
            var seen = "ADB не отвечает"
            val outcome = run(
                want,
                connect = { adb.connect() },
                shell = { cmd -> adb.shell(cmd) },
                repair = {
                    runCatching { Journal.attach(app) }
                    // Каталог принадлежит root: без него ни заменить файл, ни записать маркер.
                    adb.ensureRoot(Deadline.after(ROOT_BUDGET_MS))
                    EvoDex.ensure(app, adb)
                },
                seen = { seen = it },
                note = { Journal.line("evo.dex: $it") }
            )
            return outcome to seen
        }
    }

    /** Один проход без Android. [repair] — раскладка основного файла; остальные копии берутся с него уже на машине. */
    internal fun run(
        want: Want,
        connect: () -> Unit,
        shell: (String) -> ShellResult,
        repair: () -> Boolean,
        seen: (String) -> Unit = {},
        note: (String) -> Unit = {}
    ): Outcome {
        val first = runCatching { connect(); parse(shell(inspectCommand()).output) }.getOrNull() ?: return Outcome.NO_ADB
        seen(describe(first, want))
        val mainBad = first.marker != want.marker || damage(first.copies[MAIN], want) != null
        if (!mainBad && badStaged(first, want).isEmpty()) return Outcome.OK
        // Причину отказа и «файл был повреждён, переложен» пишет сам EvoDex. Основной файл цел — вызов это подтвердит и даст root.
        if (!repair()) return Outcome.FAILED
        // Пока чинили основной, stage() мог начать свою раскладку: решаем по свежему состоянию.
        val now = runCatching { parse(shell(inspectCommand()).output) }.getOrNull() ?: return Outcome.FAILED
        val bad = badStaged(now, want)
        if (bad.isEmpty()) return Outcome.REPAIRED
        for ((name, _) in bad) runCatching { shell(copyCommand(name)) }
        val after = runCatching { parse(shell(inspectCommand()).output) }.getOrNull()
        var ok = after != null
        for ((name, why) in bad) {
            val left = damage(after?.copies?.get(name), want)
            if (after == null || left != null) ok = false
            note("копия $name была повреждена ($why), " + if (after != null && left == null) "восстановлена" else "НЕ восстановлена: ${left ?: "ADB не ответил"}")
        }
        return if (ok) Outcome.REPAIRED else Outcome.FAILED
    }

    /** Почему копия негодна; null — цела. */
    internal fun damage(copy: Copy?, want: Want): String? = when {
        copy?.size == null -> "файла нет"
        copy.size != want.size -> "${copy.size} Б вместо ${want.size}"
        copy.sha.isNotEmpty() && copy.sha != want.sha -> "размер верный, содержимое чужое"
        else -> null
    }

    /**
     * Повреждённые копии `stage()`. Пока метка не от этой версии, раскладка ещё не прошла или идёт: чужие файлы там — не поломка, и
     * заменит их она сама.
     */
    internal fun badStaged(r: Report, want: Want): Map<String, String> =
        if (r.stage.substringBefore(':') != want.versionCode.toString()) emptyMap()
        else STAGED.mapNotNull { name -> damage(r.copies[name], want)?.let { name to it } }.toMap()

    internal fun describe(r: Report, want: Want): String {
        val marker = if (r.marker == want.marker) "маркер верный" else "маркер другой или его нет (раскладка этой версии ещё не проходила)"
        val staged = if (r.stage.substringBefore(':') == want.versionCode.toString()) "метка stage верная" else "метка stage другая или её нет"
        return "нужно: ${want.size} Б, sha256 ${want.sha.take(12)}…\n$marker, $staged\n" +
            (listOf(MAIN) + STAGED).joinToString("\n") { "$it: ${damage(r.copies[it], want) ?: "цел"}" }
    }

    /** Одна команда только на чтение. */
    internal fun inspectCommand(dir: String = EvoDex.DIR): String =
        "cd $dir 2>/dev/null; echo \"M|\$(cat evo.dex.version 2>/dev/null)\"; echo \"S|\$(cat .stage 2>/dev/null)\"; " +
            "for f in $MAIN ${STAGED.joinToString(" ")}; do [ -f \$f ] || continue; " +
            "echo \"F|\$f|\$(wc -c < \$f)|\$(sha256sum \$f 2>/dev/null | cut -c1-64)\"; done; echo $END"

    /** null — ответ оборван: это не «файла нет». */
    internal fun parse(output: String): Report? {
        val lines = output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.lastOrNull() != END) return null
        fun field(key: String) = lines.firstOrNull { it.startsWith("$key|") }?.substringAfter('|')?.trim().orEmpty()
        val copies = lines.filter { it.startsWith("F|") }.map { it.split('|') }.filter { it.size == 4 }.associate {
            val sha = it[3].trim().lowercase()
            it[1] to Copy(it[2].trim().toLongOrNull(), if (sha.length == 64) sha else "")
        }
        return Report(field("M"), field("S"), copies)
    }

    /** Копия с уже проверенного основного файла: через временный и `mv`, чтобы работающий помощник не увидел обрывок. */
    internal fun copyCommand(name: String, dir: String = EvoDex.DIR): String {
        val tmp = "$dir/$name.evo-tmp.\$\$"
        return "cp $dir/$MAIN $tmp && chmod 644 $tmp && mv -f $tmp $dir/$name || { rm -f $tmp; false; }"
    }

    /**
     * Паузы между проходами; null — больше не пробуем. Нет ADB — ждём его [ADB_WAIT_MS]: после загрузки он встаёт не сразу. Не чинится —
     * [REPAIRS] попыток, дальше проверят запуск `EvoCar`, установка и пакет логов.
     */
    internal class Retry {
        private var noAdb = 0
        private var waited = 0L
        private var failed = 0
        /** Почему остановились; null — всё в порядке. */
        var gaveUp: String? = null
            private set

        fun next(o: Outcome): Long? = when (o) {
            Outcome.OK, Outcome.REPAIRED -> null
            Outcome.NO_ADB -> {
                val pause = ADB_PAUSES.getOrElse(noAdb++) { ADB_PAUSES.last() }
                waited += pause
                if (waited <= ADB_WAIT_MS) pause else stop("при запуске не проверен: ADB не отвечал ${ADB_WAIT_MS / 60_000} мин")
            }
            Outcome.FAILED -> REPAIR_PAUSES.getOrNull(failed++)
                ?: stop("НЕ восстановлен за $REPAIRS попыток, при запуске больше не пробую; дальше проверят запуск EvoCar, установка и сбор логов")
        }

        private fun stop(why: String): Long? {
            gaveUp = why
            return null
        }

        companion object {
            private val ADB_PAUSES = listOf(3_000L, 5_000L, 10_000L, 20_000L, 30_000L, 60_000L)
            private val REPAIR_PAUSES = listOf(10_000L, 30_000L, 60_000L, 120_000L, 300_000L)
            const val ADB_WAIT_MS = 10 * 60_000L
            val REPAIRS = REPAIR_PAUSES.size + 1
        }
    }
}
