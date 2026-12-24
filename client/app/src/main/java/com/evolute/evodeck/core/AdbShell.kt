package com.evolute.evodeck.core

import android.content.Context
import android.util.Log
import com.evolute.evodeck.BuildConfig
import org.json.JSONObject
import java.io.File
import java.io.IOException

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
        stage(a)   // гарантируем свежие ассеты (штамп по versionCode:updateTime, дёшево)
        return a.shell(cmd).output
    }

    /**
     * Shell с общим сроком: соединяется с уже поднятым adbd (без DoIP-рутины), а все
     * таймауты (connect/shell) урезаны по [deadline]. Нужно фоновым клиентам (климат):
     * дефолтные 120 с недопустимы, когда ответа может не быть вовсе.
     */
    fun shell(deadline: Deadline, cmd: String): String {
        val a = connect(deadline)
        stage(a)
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
        stage(a)
        val argLine = args.joinToString(" ") { sh(it) }
        val cmd = "sh '/data/local/tmp/evodeck/apply/$script' $argLine"
        val res = a.shell(cmd)
        if (res.exitCode != 0) {
            val tail = res.output.trim().lines().lastOrNull { it.isNotBlank() }
            throw IOException("$script: ${tail?.take(200) ?: "exit ${res.exitCode}"}")
        }
        return res.output
    }

    /**
     * Как [apply], но без DoIP-рутины и с коротким сроком: только для уже поднятого
     * adbd. Запасной путь климата (evo-car.sh) не должен ждать 120 с.
     */
    fun applyLocal(deadline: Deadline, script: String, vararg args: String): String {
        val argLine = args.joinToString(" ") { sh(it) }
        return shell(deadline, "sh '/data/local/tmp/evodeck/apply/$script' $argLine")
    }

    fun installApk(file: File): String {
        val expected = InstallVerifier.inspectLocal(ctx, file)
            ?: throw IOException("APK повреждён или не читается")

        // На любом канале (не только release) нельзя ставить APK с непрочитанной подписью:
        // без неё невозможно убедиться, что файл собран нами, а не подменён на флешке/канале
        // обновлений. test/debug раньше пропускали — это и была дыра.
        if (expected.signer == null) {
            throw IOException("подпись APK не прочитана — установка отклонена")
        }

        val a = try {
            ensureAdb()
        } catch (e: IOException) {
            return installWithoutAdb(file, expected, e)
        }
        val before = InstallVerifier.state(a, expected.pkg)
        if (before != null) checkInstalled(expected, before.versionCode)

        val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val remote = "/data/local/tmp/$safeName"
        if (!a.push(file, remote, 0b110100100)) {
            throw IOException("не удалось залить APK")
        }
        try {
            a.shell("chmod 644 $remote")
            val pushed = InstallVerifier.fileInfo(a, remote)
                ?: throw IOException("APK не читается после передачи")
            if (expected.sha256.isNotBlank() && pushed.second != expected.sha256) {
                throw IOException("файл повредился при передаче (sha256 не совпал)")
            }

            val out = installRemote(remote, expected)
            val after = InstallVerifier.state(a, expected.pkg)
            val ok = after != null &&
                after.versionCode == expected.versionCode &&
                (before == null || after.lastUpdate != before.lastUpdate)
            if (!ok) {
                throw IOException("установка не подтверждена: ${out.trim().takeLast(120).ifBlank { "нет состояния пакета" }}")
            }
            return "Success ${expected.pkg} ${expected.versionName} (${expected.versionCode})"
        } finally {
            runCatching { a.shell("rm -f $remote") }
        }
    }

    /** Не понижаем версию и не меняем подпись. [current] — установленная версия, если её знает root-shell. */
    private fun checkInstalled(expected: InstallVerifier.ApkInfo, current: Long?) {
        val installed = InstallVerifier.installed(ctx, expected.pkg)
        val vc = current ?: installed?.let { InstallVerifier.versionCode(it) } ?: return
        if (vc > expected.versionCode) {
            throw IOException("на устройстве более новая версия ($vc > ${expected.versionCode})")
        }
        if (installed == null) return
        val installedSigner = InstallVerifier.signerOf(installed)
            ?: throw IOException("подпись установленной версии не прочитана — установка отклонена")
        if (installedSigner != expected.signer) {
            throw IOException("подпись APK не совпадает с установленной версией")
        }
    }

    /** ADB не поднялся: те же проверки, но установка через системное подтверждение ([SystemInstaller]). */
    private fun installWithoutAdb(file: File, expected: InstallVerifier.ApkInfo, adbError: IOException): String {
        checkInstalled(expected, null)
        try {
            return SystemInstaller.install(ctx, file, expected)
        } catch (e: InstallUnavailable) {
            Journal.line("install: без ADB не вышло — ${e.message}")
            throw InstallUnavailable("${adbError.message}. Без ADB: ${e.message}")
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

    fun installRemoteVerified(remote: String): String {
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
        Journal.line("install: запускаю evod")
        val evod = EvodInstaller.install(ctx, a, remote, expected)
        if (evod.ok) {
            return "Success ${evod.pkg.ifBlank { expected?.pkg.orEmpty() }} " +
                "${evod.versionName} (${evod.versionCode})"
        }
        throw IOException("${evod.code}: ${evod.message}")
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

    private fun stage(a: Adb) {
        // Сериализуем раскладку: параллельные клиенты (Dashboard, климат, BootReceiver)
        // не должны одновременно чистить и заливать каталоги.
        synchronized(STAGE_LOCK) { stageLocked(a) }
    }

    private fun stageLocked(a: Adb) {
        val base = "/data/local/tmp/evodeck"
        a.shell("mkdir -p $base/bin $base/agents $base/apply $base/run $base/logs; " +
            "chmod 755 $base 2>/dev/null; chmod 777 $base/run $base/logs 2>/dev/null")

        // Остатки прерванного самообновления: локальный кеш и APK в /data/local/tmp.
        runCatching { Updater.cleanupOld(ctx.cacheDir) }
        cleanupRemoteUpdates(a)

        val want = BuildConfig.VERSION_CODE.toString() + ":" + updateTime()
        val stamp = a.shell("cat $base/.stage 2>/dev/null").output.trim()
        if (stamp == want) return

        a.shell("rm -f $base/.stage")
        val names = try {
            ctx.assets.list("evodeck") ?: emptyArray()
        } catch (_: Throwable) {
            emptyArray()
        }
        // Долгоживущие скрипты прошлой версии, которых нет в новом APK (переименованы/удалены):
        // штатный `stop` старой копией (вернёт сервисы), затем kill — до удаления файлов.
        a.shell(stopOrphanScriptsCmd(base, names.filter { it.endsWith(".sh") }))
        // Убираем файлы ассетов прошлых версий любого вида (в т.ч. без расширения и .ko).
        // В apply/ сохраняем только состояние: статусы (status-*), аварийный выключатель
        // killed и флаги диагностики sysrq-on/early-suspend; agents/ и bin/ — целиком
        // staging; run/logs не трогаем.
        a.shell(
            "for f in $base/apply/*; do [ -e \"\$f\" ] || continue; " +
                "case \"\${f##*/}\" in status-*|killed|sysrq-on|early-suspend) ;; " +
                "*) rm -rf \"\$f\" 2>/dev/null ;; esac; done; " +
                "rm -rf $base/agents/* $base/bin/* 2>/dev/null; " +
                "mkdir -p $base/apply $base/agents $base/bin $base/run $base/logs; " +
                "chmod 755 $base $base/apply $base/agents $base/bin 2>/dev/null; " +
                "chmod 777 $base/run $base/logs 2>/dev/null"
        )
        cleanupStageCache()

        for (name in names) {
            when {
                name.endsWith(".sh") ->
                    pushAsset(a, "evodeck/$name", "$base/apply/$name", 0b111101101)
                name.endsWith(".dex") -> {
                    pushAsset(a, "evodeck/$name", "$base/apply/$name", 0b110100100)
                    pushAsset(a, "evodeck/$name", "$base/agents/$name", 0b110100100)
                }
                name.endsWith(".json") -> {
                    pushAsset(a, "evodeck/$name", "$base/apply/$name", 0b110100100)
                    pushAsset(a, "evodeck/$name", "$base/agents/$name", 0b110100100)
                }
                name.endsWith(".so") ->
                    pushAsset(a, "evodeck/$name", "$base/bin/$name", 0b110100100)
                name == "evo-inject32" || name == "evo-inject64" ->
                    pushAsset(a, "evodeck/$name", "$base/bin/$name", 0b111101101)
            }
        }

        trimLogs(a)

        a.shell("printf '%s' '$want' > $base/.stage; chmod 666 $base/.stage")
        Log.i("AdbShell", "staged assets: ${names.size}")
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

    /**
     * Сравнение по sha256, а не только по размеру: правка ассета того же размера
     * в новом APK иначе не доезжает до устройства. Заливка идёт в `*.evo-tmp` и
     * заменяет файл атомарным rename — работающий evo-inject не получает ETXTBSY.
     * Если `sha256sum` на устройстве недоступен (пустой ответ), файл просто
     * перезаливается: это медленнее, но безопаснее пропуска обновления.
     */
    private fun pushAsset(a: Adb, asset: String, remote: String, mode: Int) {
        val local = File(ctx.cacheDir, "stage_" + updateTime() + "_" + asset.replace('/', '_'))
        val assetLen = try {
            ctx.assets.openFd(asset).use { it.length }
        } catch (_: Throwable) {
            -1L
        }
        if (!local.exists() || (assetLen >= 0 && local.length() != assetLen)) {
            local.parentFile?.mkdirs()
            ctx.assets.open(asset).use { input ->
                local.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val localSha = InstallVerifier.sha256(local)
        val remoteSha = a.shell("sha256sum ${sh(remote)} 2>/dev/null")
            .output.trim().substringBefore(' ').lowercase()
        if (localSha.isEmpty() || remoteSha != localSha) {
            val tmp = "$remote.evo-tmp"
            a.shell("rm -f ${sh(tmp)} 2>/dev/null; true")
            if (!a.push(local, tmp, mode)) {
                a.shell("rm -f ${sh(tmp)} 2>/dev/null; true")
                throw IOException("не удалось залить $asset")
            }
            val octal = Integer.toOctalString(mode)
            val r = a.shell(
                "chmod $octal ${sh(tmp)} 2>/dev/null; " +
                    "mv -f ${sh(tmp)} ${sh(remote)} 2>/dev/null || { rm -f ${sh(tmp)}; exit 1; }"
            )
            if (r.exitCode != 0) {
                throw IOException("не удалось заменить $remote (exit ${r.exitCode})")
            }
        }
        a.shell("chmod ${Integer.toOctalString(mode)} ${sh(remote)} 2>/dev/null")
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

    /** Старые копии `stage_<updateTime>_*` в cacheDir после обновления APK больше не нужны (~80 МБ). */
    private fun cleanupStageCache() {
        runCatching {
            val keep = "stage_${updateTime()}_"
            ctx.cacheDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("stage_") && !f.name.startsWith(keep)) {
                    f.deleteRecursively()
                }
            }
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
        private val STAGE_LOCK = Any()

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

