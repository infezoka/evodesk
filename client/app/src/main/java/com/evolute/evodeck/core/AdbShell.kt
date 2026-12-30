package com.evolute.evodeck.core

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.evolute.evodeck.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Раскладывает ассеты из APK EvoDeck (assets/evodeck) в /data/local/tmp/evodeck и запускает
 * apply-скрипты EvoDeck (`evo-*`).
 *
 * Контракт:
 *   evodeck/apply/ (sh-скрипты evo-*) + evo-inject + evo-inject32
 *   evodeck/bin/{evo-inject,evo-inject32}
 *   evodeck/agents/ (js-агенты)
 *   evodeck/run, evodeck/logs, /dev/evodeck
 */
class AdbShell(private val ctx: Context) {

    /** Кэш сессии; читается и меняется только под монитором этого AdbShell. */
    @Volatile
    private var adb: Adb? = null

    /**
     * Вытесненные из кэша живые сессии: ими ещё может пользоваться другой поток
     * (Dashboard делит один AdbShell между корутинами), поэтому закрываем их не сразу,
     * а через [RETIRE_GRACE_MS] или в [close].
     */
    private val retired = ArrayList<Pair<Adb, Long>>()

    fun connect(): Adb = connect(Deadline.NONE)

    /**
     * @param deadline общий срок BootReceiver: таймауты подключения и shell урезаются им,
     *   а кэшированная сессия не используется (у неё могли остаться длинные таймауты).
     */
    @Synchronized
    private fun connect(deadline: Deadline): Adb {
        reapRetired(force = false)
        if (deadline.unlimited) {
            val current = adb
            if (current != null) {
                if (current.ping() == null) return current
                // Сессия мертва (adbd перезапущен/порт закрыт) — подтверждённый root
                // тоже мог пропасть: следующий ensureRoot проверит заново.
                Adb.forgetRoot()
                current.close()
                adb = null
            }
            val fresh = Adb(ctx)
            connectOrForget(fresh)
            adb = fresh
            return fresh
        }
        // Живую кэшированную сессию не закрываем сразу: ею может работать другой поток.
        adb?.let { retire(it) }
        adb = null
        val fresh = Adb(
            ctx,
            socketTimeout = deadline.cap(SHELL_TIMEOUT_MS).coerceAtLeast(1_500L).toInt(),
            connectTimeout = deadline.cap(CONNECT_TIMEOUT_MS).coerceAtLeast(1_000L).toInt()
        )
        connectOrForget(fresh)
        adb = fresh
        return fresh
    }

    /** connect с сбросом кэша root при неудаче: после сбоя соединения root не гарантирован. */
    private fun connectOrForget(a: Adb) {
        try {
            a.connect()
        } catch (t: Throwable) {
            Adb.forgetRoot()
            runCatching { a.close() }
            throw t
        }
    }

    private fun retire(a: Adb) {
        retired.add(a to System.currentTimeMillis())
    }

    /** Закрыть вытесненные сессии старше [RETIRE_GRACE_MS] (или все при [force]). */
    private fun reapRetired(force: Boolean) {
        val now = System.currentTimeMillis()
        val it = retired.iterator()
        while (it.hasNext()) {
            val (a, at) = it.next()
            if (force || now - at >= RETIRE_GRACE_MS) {
                runCatching { a.close() }
                it.remove()
            }
        }
    }

    /** Сбросить кэш, только если там всё ещё [a] (чужую свежую сессию не трогаем). */
    @Synchronized
    private fun dropIfCached(a: Adb) {
        if (adb === a) adb = null
        runCatching { a.close() }
    }

    /**
     * Живой ADB: если adbd уже отвечает (`echo ok`) — сразу сессия (`adb_enabled` ≠ 1
     * включается в фоне, без ожидания); иначе вендорская
     * DoIP-рутина, после неё adbd ожидается повтором с реальной проверкой `echo ok`
     * (`Dadb.create` соединения не открывает), а не одиночным `connect()`.
     *
     * @param deadline общий срок BootReceiver; [Deadline.NONE] — поведение как раньше
     */
    fun ensureAdb(deadline: Deadline = Deadline.NONE): Adb {
        val first = checkAdb(deadline)
        if (first is AdbCheck.Up) {
            if (healAllowed(first.enabled, System.currentTimeMillis())) {
                // adbd уже отвечает и shell работает, но настройка adb_enabled сброшена
                // (после апдейта/ребута DoIP-рутина может не ответить). Включаем её через
                // уже полученную shell-сессию в фоне: `settings put` на F515 может идти
                // десятки секунд, критический путь его не ждёт.
                runCatching { first.session.shell(AdbEnabledPolicy.HEAL_CMD) }
                Journal.line("adb: adbd отвечает, adb_enabled=${first.enabled}; включение в фоне")
            }
            return persisted(promoteRoot(first.session, deadline))
        }
        Log.i("AdbShell", AdbWait.describe(first))
        // logcat на F515 не виден: без права раньше в журнал попадал только итог DoIP, а не причина.
        Journal.line(
            "adb: adbd не отвечает (${(first as AdbCheck.Down).reason.take(80)}); adb_enabled=${AdbAutoEnable.read(ctx) ?: "?"}, " +
                "tcp:5555 ${if (AdbAutoEnable.tcpListening()) "слушает" else "закрыт"}, " +
                "WRITE_SECURE_SETTINGS ${if (AdbAutoEnable.canWrite(ctx)) "есть" else "нет"}"
        )
        if (deadline.expired) throw IOException("не успели за отведённое время: ADB не поднят")

        // Без root-ADB: вендор при загрузке сбрасывает adb_enabled=0, и adbd не стартует.
        // С WRITE_SECURE_SETTINGS пишем настройку сами (как тумблер «Отладка по USB»)
        // и ждём adbd до 6 с — обычно этого достаточно, DoIP не нужен.
        // С 1.80 — через политику: если 5555 уже слушает (adbd перезапускается после root:
        // или ждёт авторизации ключа), 1→0 не пишем — это остановило бы adbd и чужие сессии.
        if (AdbAutoEnable.canWrite(ctx)) {
            runCatching { AdbAutoEnable.bringUp(ctx, "ensureAdb", deadline.within(AUTO_ENABLE_BUDGET_MS)) }
                .onFailure { Journal.line("adb: автовключение — ошибка ${it.message ?: it.javaClass.simpleName}") }
            val until = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < until && !deadline.expired) {
                Thread.sleep(500)
                val c = checkAdb(deadline)
                if (c is AdbCheck.Up) return persisted(promoteRoot(c.session, deadline))
            }
        }

        val recipe = try {
            Recipe.fromJson(
                JSONObject(ctx.assets.open("recipe.json").bufferedReader().use { it.readText() })
            )
        } catch (e: Throwable) {
            throw IOException("recipe: ${e.message}")
        }
        val doip = DoipFlight.process.run(deadline) {
            val trace = ArrayList<String>()
            val ok = Doip { Log.i("Doip", it); trace += it }.enable(recipe, deadline.within(DOIP_BUDGET_MS))
            val res = DoipFlight.Result(ok, DoipTrace.summary(trace), cut = !ok && deadline.expired)
            if (!ok) Journal.line("adb: DoIP не помог — ${res.summary}")
            res
        }
        if (!doip.ok) throw IOException(DoipTrace.failText(AdbAutoEnable.canWrite(ctx), AdbAutoEnable.tcpListening()))
        val (session, why) = AdbWait.await(deadline.within(AdbWait.AFTER_DOIP_MS)) { checkAdb(deadline) }
        if (session != null) {
            Log.i("AdbShell", "adb: подключено после DoIP-рутины")
            return persisted(promoteRoot(session, deadline))
        }
        throw IOException("ADB включён DoIP-рутиной, но ${Adb.HOST}:${Adb.PORT} не ответил: $why")
    }

    /** ADB жив — сразу закрепляем его на следующие загрузки ([AdbPersist]). */
    private fun persisted(session: Adb): Adb = session.also { AdbPersist.ensure(ctx, it) }

    /**
     * adbd отвечает, но может работать от shell (uid 2000) — тогда EvoCar/EvoHvacDaemon/
     * EvoInstall не работают. [Adb.ensureRoot] (не чаще [AdbRootPolicy]) просит adbd
     * перезапуститься от root и переподключает ту же сессию. Не вышло (production adbd) —
     * возвращаем рабочую shell-сессию: self-heal adb_enabled уже сделан.
     */
    private fun promoteRoot(session: Adb, deadline: Deadline): Adb {
        val root = runCatching { session.ensureRoot(deadline) }.getOrDefault(false)
        // true: root был или подтверждён по новой сессии. false: либо перезапуска не было
        // (сессия жива), либо новый adbd не успел ответить — тогда одна свежая попытка.
        if (root || session.ping() == null) return session
        // logcat на этой прошивке не виден — в Journal.
        Journal.line("adb: сессия без root, adbd не ответил после перезапуска")
        val retry = checkAdb(deadline)
        if (retry is AdbCheck.Up) return retry.session
        throw IOException("ADB после перезапуска adbd не ответил: ${(retry as AdbCheck.Down).reason}")
    }

    /**
     * Одна проверка: новая сессия и `echo ok` — этого достаточно для Up. `adb_enabled`
     * читается из файла настроек ([AdbEnabledPolicy.READ_CMD]), не `settings get`
     * (на F515 ~38 с); сбой чтения не делает adbd «мёртвым».
     */
    private fun checkAdb(deadline: Deadline): AdbCheck<Adb> {
        if (deadline.expired) return AdbCheck.Down("срок вышел")
        val fresh = try {
            connect(deadline)
        } catch (t: Throwable) {
            return AdbCheck.Down(t.message ?: t.javaClass.simpleName)
        }
        fresh.ping()?.let { reason ->
            dropIfCached(fresh)
            return AdbCheck.Down(reason)
        }
        val enabled = runCatching {
            AdbEnabledPolicy.parse(fresh.shell(AdbEnabledPolicy.READ_CMD).output)
        }.getOrDefault("")
        return AdbCheck.Up(fresh, enabled)
    }

    fun shell(cmd: String): String {
        val a = connect()
        stage(a)   // гарантируем целые ассеты текущей версии (одна команда на чтение)
        return a.shell(cmd).output
    }

    /**
     * Shell с общим сроком: соединяется с уже поднятым adbd (без DoIP-рутины), а все
     * таймауты (connect/shell) урезаны по [deadline]. Нужно фоновым клиентам (климат):
     * дефолтные 120 с недопустимы, когда ответа может не быть вовсе.
     */
    fun shell(deadline: Deadline, cmd: String): String {
        val a = connect(deadline)
        stage(a, deadline)
        return a.shell(cmd).output
    }

    fun adb(): Adb = connect()

    /** Запуск apply-скрипта: apply("evo-adapter.sh", "on"). */
    fun apply(script: String, vararg args: String): String = apply(Deadline.NONE, script, *args)

    /**
     * То же, но все шаги (ensureAdb, stage, shell) считаются от общего срока BootReceiver.
     */
    fun apply(deadline: Deadline, script: String, vararg args: String): String {
        val a = ensureAdb(deadline)
        stage(a, deadline)
        requireDex(a, script, args)
        val argLine = args.joinToString(" ") { sh(it) }
        val cmd = "sh '/data/local/tmp/evodeck/apply/$script' $argLine"
        val res = a.shell(cmd)
        if (res.exitCode != 0) {
            val tail = res.output.trim().lines().lastOrNull { it.isNotBlank() }
            throw IOException("$script: ${tail?.take(200) ?: "exit ${res.exitCode}"}")
        }
        if (res.output.isBlank()) throw IOException(ApplyReply.silent(script))
        return res.output
    }

    /**
     * Как [apply], но без DoIP-рутины и с коротким сроком: только для уже поднятого
     * adbd. Запасной путь климата (evo-car.sh) не должен ждать 120 с.
     */
    fun applyLocal(deadline: Deadline, script: String, vararg args: String): String {
        val a = connect(deadline)
        stage(a, deadline)
        requireDex(a, script, args)
        val argLine = args.joinToString(" ") { sh(it) }
        return a.shell("sh '/data/local/tmp/evodeck/apply/$script' $argLine").output
    }

    /** Скрипту нужен `evo.dex`, а копия повреждена и не чинится — не запускаем: он открыл бы окно SELinux и упал с кодом 134. */
    private fun requireDex(a: Adb, script: String, args: Array<out String>) {
        val copy = StagedDex.needed(script, args.toList()) ?: return
        val why = StagedDex.prepare(ctx, a, copy)?.let { EvoDex.refused(script, it) }
        EvoDex.refusals.note(script, why)
        if (why != null) throw IOException(why)
    }

    fun installApk(file: File): String = EvodInstaller.exclusive { installExclusive(file) }

    private fun installExclusive(file: File): String {
        val expected = InstallVerifier.inspectLocal(ctx, file)
            ?: throw ApkRejected("APK повреждён или не читается")

        // На любом канале (не только release) нельзя ставить APK с непрочитанной подписью:
        // без неё невозможно убедиться, что файл собран нами, а не подменён на флешке/канале
        // обновлений. test/debug раньше пропускали — это и была дыра.
        if (expected.signer == null) {
            throw ApkRejected("подпись APK не прочитана — установка отклонена")
        }

        val a = try {
            ensureAdb()
        } catch (e: IOException) {
            return installWithoutAdb(file, expected, e)
        }
        val before = InstallVerifier.state(a, expected.pkg)
        if (before != null) checkInstalled(expected, before.versionCode)
        // До передачи: тот же файл на машине ещё может читать evod прошлой попытки.
        EvodInstaller.busy(ctx, a)?.let { throw InstallUnavailable(it) }

        val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val remote = "/data/local/tmp/$safeName"
        // Копии обновлений, которые не удалось убрать за собой (процесс убит, установка шла дольше срока).
        a.shell("find /data/local/tmp -maxdepth 1 -name 'update-*.apk' -mmin +60 -exec rm -f {} + 2>/dev/null")
        // Сбои передачи — не вина APK: он проверен, повтор не должен качать его заново.
        if (!a.push(file, remote, 0b110100100)) {
            runCatching { a.shell("rm -f $remote") }
            throw InstallUnavailable("не удалось залить APK (нет места или связи)")
        }
        var keepRemote = false
        try {
            a.shell("chmod 644 $remote")
            val pushed = InstallVerifier.fileInfo(a, remote)
                ?: throw InstallUnavailable("APK не читается после передачи")
            if (expected.sha256.isNotBlank() && pushed.second != expected.sha256) {
                throw InstallUnavailable("файл повредился при передаче (sha256 не совпал)")
            }

            val out = try {
                installRemote(remote, expected)
            } catch (e: EvodFailure) {
                if (EvodPolicy.mayFallback(e.code)) {
                    return installWithoutEvod(file, expected, e, InstallVerifier.state(a, expected.pkg)?.versionCode)
                }
                keepRemote = EvodPolicy.isPending(e.code)
                throw when {
                    EvodPolicy.isUnknown(e.code) -> InstallPending(e.message.orEmpty())
                    EvodPolicy.apkIsFine(e.code) -> InstallUnavailable(e.message.orEmpty())
                    else -> ApkRejected(e.message.orEmpty())
                }
            }
            val after = InstallVerifier.state(a, expected.pkg)
                ?: throw InstallPending("установщик сообщил об успехе, но PackageManager не ответил; проверьте версию перед повтором")
            val ok = after.versionCode == expected.versionCode &&
                (before == null || after.lastUpdate != before.lastUpdate)
            if (!ok) {
                throw IOException("установка не подтверждена: ${out.trim().takeLast(120).ifBlank { "нет состояния пакета" }}")
            }
            return "Success ${expected.pkg} ${expected.versionName} (${expected.versionCode})"
        } finally {
            if (!keepRemote) runCatching { a.shell("rm -f $remote") }
        }
    }

    /** Не понижаем версию и не меняем подпись. [current] — установленная версия, если её знает root-shell. */
    private fun checkInstalled(expected: InstallVerifier.ApkInfo, current: Long?) {
        val installed = InstallVerifier.installed(ctx, expected.pkg)
        val vc = current ?: installed?.let { InstallVerifier.versionCode(it) } ?: return
        if (vc > expected.versionCode) {
            throw ApkRejected("на устройстве более новая версия ($vc > ${expected.versionCode})")
        }
        if (installed == null) return
        val installedSigner = InstallVerifier.signerOf(installed)
            ?: throw InstallUnavailable("подпись установленной версии не прочитана — установка отклонена")
        if (installedSigner != expected.signer) {
            throw ApkRejected("подпись APK не совпадает с установленной версией")
        }
    }

    /** ADB не поднялся: те же проверки, но установка через системное подтверждение ([SystemInstaller]). */
    private fun installWithoutAdb(file: File, expected: InstallVerifier.ApkInfo, adbError: IOException): String {
        checkInstalled(expected, null)
        EvodInstaller.busyWithoutAdb(ctx)?.let { throw InstallUnavailable("${adbError.message}. Без ADB: $it") }
        try {
            return SystemInstaller.install(ctx, file, expected)
        } catch (e: InstallUnavailable) {
            Journal.line("install: без ADB не вышло — ${e.message}")
            throw InstallUnavailable("${adbError.message}. Без ADB: ${e.message}")
        }
    }

    /**
     * Root-установщик не запустился (`evo.dex` не лёг, `app_process` упал) и до PackageInstaller не дошёл: тот же APK
     * один раз отдаём системному подтверждению. Подпись и версия уже проверены, запрет прошивки не обходим.
     */
    private fun installWithoutEvod(file: File, expected: InstallVerifier.ApkInfo, evod: EvodFailure, current: Long?): String {
        checkInstalled(expected, current)
        try {
            return SystemInstaller.install(ctx, file, expected, adb = true)
        } catch (e: InstallUnavailable) {
            Journal.line("install: без evod не вышло — ${e.message}")
            throw InstallUnavailable("${evod.message}. Системный установщик: ${e.message}")
        }
    }

    /** Установка APK с флешки: имя пакета заранее неизвестно, результат — по diff до/после. */
    /** Копирует APK с флешки в кэш приложения, чтобы разобрать пакет и подпись. */
    fun copyForInspection(source: String): File? {
        val a = ensureAdb()
        val dst = File(ctx.cacheDir, "inspect-${System.currentTimeMillis()}.apk")
        val uid = a.shell("stat -c %u ${sh(ctx.applicationInfo.dataDir)}").output.trim().ifBlank { "2000" }
        a.shell(
            "cp -f ${sh(source)} ${sh(dst.absolutePath)} && " +
                "chown $uid ${sh(dst.absolutePath)} && chmod 600 ${sh(dst.absolutePath)}"
        )
        return if (dst.exists() && dst.length() > 0) dst else null
    }

    fun installRemoteVerified(remote: String): String = EvodInstaller.exclusive { installRemoteExclusive(remote) }

    private fun installRemoteExclusive(remote: String): String {
        val a = ensureAdb()
        val src = InstallVerifier.fileInfo(a, remote)
            ?: throw IOException("файл APK не читается")
        val before = InstallVerifier.allVersions(a)
        val out = installRemote(remote, null)
        val after = InstallVerifier.allVersions(a)
        val changed = after.filter { (pkg, vc) -> before[pkg] != vc || pkg !in before }
        if (changed.size != 1) {
            throw IOException("не удалось подтвердить установку (изменено ${changed.size} пакетов): ${out.trim().takeLast(100)}")
        }
        val (pkg, vc) = changed.entries.first()
        val sha = InstallVerifier.installedSha(a, pkg)
        if (sha != null && sha != src.second) {
            throw IOException("установленный APK не совпадает с файлом (sha256)")
        }
        return "Success $pkg (versionCode $vc)"
    }

    /**
     * Установка APK, лежащего на устройстве. Вендор F515 может блокировать
     * adb-установку ("adb install be disabled") — тогда ставим через evod (PackageInstaller
     * от root).
     */
    fun installRemote(remote: String, expected: InstallVerifier.ApkInfo? = null): String {
        val a = ensureAdb()

        val size = a.shell("stat -c %s ${sh(remote)} 2>/dev/null").output.trim().toLongOrNull() ?: 0L
        if (size <= 0L) throw IOException("APK не читается на устройстве (0 байт)")

        // Сразу evod (PackageInstaller от root): `pm install` на F515 может висеть
        // минутами (проверено 20.12.2026: pm install 2+ мин без ответа), а evod ставит
        // за секунды и возвращает JSON-результат.
        val evod = EvodInstaller.install(ctx, a, remote, expected)
        if (evod.ok) {
            return "Success ${evod.pkg.ifBlank { expected?.pkg.orEmpty() }} " +
                "${evod.versionName} (${evod.versionCode})"
        }
        throw EvodFailure(evod.code, evod.message)
    }

    @Synchronized
    fun close() {
        adb?.close()
        adb = null
        reapRetired(force = true)
    }

    // ------------------------------------------------------------------

    private fun pidOf(a: Adb, pkg: String): String {
        val out = a.shell("pidof $pkg 2>/dev/null | awk '{print \$1}'").output
        return out.trim().split(Regex("\\s+")).firstOrNull() ?: ""
    }

    /**
     * Ассеты на машине — те же, что в APK ([StageFiles]). Проверка идёт без блокировок, поэтому обычный вызов никого не ждёт.
     * Не разложились — исключение: запускать пустой скрипт нельзя.
     */
    private fun stage(a: Adb, deadline: Deadline = Deadline.NONE) {
        val want = BuildConfig.VERSION_CODE.toString() + ":" + updateTime()
        val now = SystemClock.elapsedRealtime()
        val broken = stageBroken
        if (broken != null && now < broken.second) throw IOException(broken.first)
        val full = fullAt == 0L || now - fullAt >= StageFiles.FULL_EVERY_MS
        try {
            if (full) {
                // Остатки прерванного самообновления: локальный кеш и APK в /data/local/tmp.
                runCatching { Updater.cleanupOld(ctx.cacheDir) }
                cleanupRemoteUpdates(a)
            }
            stageOnce(a, want, full, deadline)
            if (full) {
                if (fullAt == 0L) Log.i("AdbShell", "staged assets checked")
                fullAt = SystemClock.elapsedRealtime()
            }
            stageBroken = null
            EvoDex.refusals.note(STAGE_NOTE, null)
        } catch (t: Throwable) {
            val why = t.message ?: t.javaClass.simpleName
            // Нет места или прав: не гонять полсотни файлов на каждый вызов. Обрыв связи сюда не относится.
            if (t is StageFiles.Broken) stageBroken = why to SystemClock.elapsedRealtime() + BROKEN_PAUSE_MS
            EvoDex.refusals.note(STAGE_NOTE, why)
            throw t
        }
    }

    /** Писать может один поток одного процесса. */
    private fun exclusive(deadline: Deadline, block: () -> Unit) {
        // Параллельные клиенты (Dashboard, климат, BootReceiver) не должны одновременно
        // чистить и заливать каталоги. С общим сроком (BootReceiver)
        // не ждём чужой зависший ADB бесконечно: ANR 14:12 — boot стоял на этом lock дольше
        // 60 с broadcast-лимита.
        val locked = if (deadline.unlimited) {
            STAGE_LOCK.lock()
            true
        } else {
            val ms = deadline.remainingMs().coerceAtLeast(1L)
            STAGE_LOCK.tryLock(ms, TimeUnit.MILLISECONDS)
        }
        if (!locked) throw IOException("stage: другой ADB-вызов не освободил подготовку до срока")
        try {
            // Каталог DE: до разблокировки обычный filesDir недоступен.
            StageFiles.acrossProcesses(File(ctx.createDeviceProtectedStorageContext().filesDir, STAGE_LOCK_FILE), deadline, block)
        } finally {
            STAGE_LOCK.unlock()
        }
    }

    private fun stageOnce(a: Adb, want: String, full: Boolean, deadline: Deadline) {
        val items = StageFiles.expected(ctx)
        StageFiles.ensure(
            want, items, full,
            io = object : StageFiles.Io {
                override fun shell(cmd: String): ShellResult = a.shell(cmd)
                override fun push(local: File, remote: String, mode: Int): String? = a.pushError(local, remote, mode)
            },
            read = { name -> ctx.assets.open("evodeck/$name").use { it.readBytes() } },
            cache = ctx.cacheDir,
            deadline = deadline,
            locked = { block -> exclusive(deadline, block) },
            // Долгоживущие скрипты прошлой версии, которых нет в новом APK (переименованы/удалены):
            // штатный `stop` старой копией (вернёт сервисы), затем kill — до удаления файлов.
            upgrade = {
                a.shell(stopOrphanScriptsCmd(StageFiles.BASE, items.map { it.asset }.filter { it.endsWith(".sh") }))
                trimLogs(a)
            },
            note = { Journal.line(it) }
        )
    }

    /**
     * Обрезка логов `/data/local/tmp/evodeck/logs` по квоте.
     *
     * Логи растут до заполнения `/data/local/tmp`, поэтому приложение само держит квоту:
     * старое (старше [LOG_MAX_AGE_DAYS]) удаляем, большое (больше [LOG_MAX_BYTES]) обнуляем.
     *
     * Обнуление через `: > "$f"`, а не `truncate -s 0`: на части прошивок toybox без truncate.
     * Каталога может не быть — ошибки игнорируются, stage() падать не должен.
     */
    fun trimLogs(a: Adb) {
        val dir = LOG_DIR
        // Числа в find повторяют LOG_MAX_AGE_DAYS (7 дней) и LOG_MAX_BYTES (5 МиБ):
        // менять их вместе с константами, они держат одну квоту.
        a.shell("find $dir -type f -mtime +7 -delete 2>/dev/null; true")
        a.shell(
            "for f in \$(find $dir -type f -size +5M 2>/dev/null); " +
                "do : > \"\$f\"; done 2>/dev/null; true"
        )
        Log.i("AdbShell", "trimmed logs: $dir (age>${LOG_MAX_AGE_DAYS}d, size>${LOG_MAX_BYTES / (1024 * 1024)}M)")
    }

    /** Удаляет с устройства `/data/local/tmp/update-<vc>.apk` не новее установленной версии. */
    private fun cleanupRemoteUpdates(a: Adb) {
        val cur = BuildConfig.VERSION_CODE
        runCatching {
            a.shell(
                "for f in /data/local/tmp/update-*.apk; do " +
                    "[ -f \"\$f\" ] || continue; " +
                    "v=\${f##*-}; v=\${v%.apk}; " +
                    "case \"\$v\" in ''|*[!0-9]*) continue;; esac; " +
                    "[ \"\$v\" -le $cur ] && rm -f \"\$f\"; " +
                    "done 2>/dev/null; true"
            )
        }
    }

    private fun updateTime(): Long = try {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
    } catch (_: Throwable) {
        0L
    }

    private fun sh(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    companion object {
        /** Общий lock раскладки ассетов для всех экземпляров AdbShell в процессе. */
        private val STAGE_LOCK = ReentrantLock()
        /** То же между процессами приложения. */
        private const val STAGE_LOCK_FILE = "stage.lock"
        private const val STAGE_NOTE = "ассеты"
        private const val BROKEN_PAUSE_MS = 15_000L

        /** Когда этот процесс последний раз сверил sha256 всех файлов; 0 — ещё нет. */
        @Volatile private var fullAt = 0L
        /** Причина неудачной раскладки и до какого момента не пробовать снова. */
        @Volatile private var stageBroken: Pair<String, Long>? = null

        /** Вытесненная из кэша сессия живёт столько (с запасом на shell-таймаут 120 с). */
        const val RETIRE_GRACE_MS = 150_000L

        /** Фоновый `settings put adb_enabled` — не чаще раза в это время на процесс. */
        const val HEAL_MIN_INTERVAL_MS = 5 * 60_000L

        @Volatile
        private var lastHealAt = 0L

        /**
         * Запускать ли фоновый self-heal: только если adb_enabled реально прочитан и не "1"
         * (пустое — файл не читается без root: лечить вслепую не будем) и с прошлого
         * запуска прошло [HEAL_MIN_INTERVAL_MS]. Захватывает слот атомарно.
         */
        @Synchronized
        internal fun healAllowed(value: String, now: Long): Boolean {
            if (value.isEmpty() || !AdbEnabledPolicy.needsHeal(value)) return false
            if (lastHealAt != 0L && now - lastHealAt < HEAL_MIN_INTERVAL_MS) return false
            lastHealAt = now
            return true
        }

        internal fun resetHealForTest() {
            lastHealAt = 0L
        }

        /**
         * Shell-команда: найти процессы, запущенные из `$base/apply/<x>.sh`, где `<x>.sh` нет
         * среди [keep] (скрипт прошлой версии), один раз вызвать у старой копии `stop`
         * и добить оставшиеся pid. Скрипты текущей версии не трогает. Ошибки игнорируются.
         *
         * Кандидаты отбираются одним `grep -al` по всем `/proc/<pid>/cmdline` (без `-F`:
         * toybox `-F` не видит текст после NUL), и только по ним идёт точная проверка
         * аргумента `tr | grep`. Раньше `tr | grep` запускался на каждый из ~400 pid:
         * на F515 20.12.2026 — 14 с в покое и минуты под нагрузкой; новый вариант — ~0,2 с.
         */
        fun stopOrphanScriptsCmd(base: String, keep: Collection<String>): String {
            val keepList = keep.filter { it.matches(Regex("[A-Za-z0-9._-]+")) }.joinToString(" ")
            return "keep=' $keepList '; done_=' '; " +
                "for c in \$(grep -al '$base/apply/' /proc/[0-9]*/cmdline 2>/dev/null); do " +
                "p=\${c%/cmdline}; " +
                "s=\$(tr '\\000' '\\n' 2>/dev/null < \$p/cmdline | grep -m1 '^$base/apply/[^/]*\\.sh\$'); " +
                "[ -n \"\$s\" ] || continue; n=\${s##*/}; " +
                "case \"\$keep\" in *\" \$n \"*) continue;; esac; " +
                "case \"\$done_\" in *\" \$n \"*) ;; *) done_=\"\$done_\$n \"; " +
                "[ -f \"\$s\" ] && sh \"\$s\" stop >/dev/null 2>&1;; esac; " +
                "kill \${p##*/} 2>/dev/null; " +
                "done; true"
        }

        const val ENGINE_PKG = "com.seres.engineeringmode"
        const val SYSTEMUI = "com.android.systemui"

        /** Бюджет DoIP-рутины, когда ADB не отвечает: BootReceiver ограничен по времени. */
        const val DOIP_BUDGET_MS = 25_000L

        /** Автовключение adb_enabled в ensureAdb: ≤3 записи с ожиданием TCP (AdbAutoEnablePolicy). */
        const val AUTO_ENABLE_BUDGET_MS = 12_000L

        /** Таймаут одной shell-команды в BootReceiver: 45 с срока + 8 с < 60 с лимита broadcast. */
        const val SHELL_TIMEOUT_MS = 8_000L

        /** Таймаут установки соединения с adbd (127.0.0.1:5555). */
        const val CONNECT_TIMEOUT_MS = 8_000L

        /** Каталог логов apply-скриптов и агентов на машине. */
        const val LOG_DIR = "/data/local/tmp/evodeck/logs"

        /**
         * Квота логов: файлы старше 7 дней удаляются, файлы больше 5 МиБ обнуляются.
         * Квоту держит [trimLogs], иначе `/data/local/tmp` забивается логами.
         */
        const val LOG_MAX_AGE_DAYS = 7
        const val LOG_MAX_BYTES = 5 * 1024 * 1024
    }
}

