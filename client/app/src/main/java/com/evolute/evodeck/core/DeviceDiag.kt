package com.evolute.evodeck.core

import java.io.File

/**
 * Дополнительная диагностика кнопки «Логи → Отправить разработчику»: хвосты логов хуков,
 * климата, heartbeat, tombstones, crash-buffer и сведения о сборке/прошивке.
 *
 * Всё это лежит вне `files/` приложения, поэтому читается root-shell'ом; готовый текст
 * проходит [DiagBundle.writeText] (VIN/серийник маскируются), а большие выводы ограничены
 * в самих командах. Команды — обычные строки, чтобы их можно было проверить JVM-тестами.
 */
object DeviceDiag {

    /**
     * [explain] дописывает к сырому выводу расшифровку: разбирать её на ПК иначе нечем. [head] — сводка перед ним:
     * её видно, не листая файл.
     */
    data class Extra(
        val name: String, val cmd: String, val deadlineMs: Long,
        val explain: ((String) -> String)? = null, val head: ((String) -> String)? = null
    )

    const val HOOK_MAX = 16_384
    /** hvacd.log пишет причины permissive-окон климата — хвост длиннее, чем у хуков. */
    const val HVAC_LOG_MAX = 32_768
    /** Хвост app-лога климата files/hvac.log. */
    const val APP_HVAC_LOG_MAX = 4_096
    const val SKIPPED = "(пропущено: ADB не ответил)"
    const val TOMBSTONE_MAX = 200_000
    const val CRASH_LINES = 400
    const val HOST_APK_MAX_BYTES = 32L * 1024 * 1024
    const val HOST_APK_TOTAL_MAX = 48L * 1024 * 1024

    /** Кто на этой машине может говорить: ассистент, Настройки, голосовое управление, системный синтез. */
    val VOICE_PACKAGES = listOf(
        MuteVoicePlan.TARGET, "com.seres.settings", "com.seres.voicecontrol", "com.seres.agent", "com.google.android.tts", "com.svox.pico",
        // Их EvoDeck не глушит — по пакету логов это должно быть видно.
        "ru.yandex.yandexnavi", "ru.yandex.yandexmaps", "com.huawei.maps.auto.app"
    )

    /** Кого ещё проверить на запрет звука: навигация и сторонние помощники. Неустановленные команда пропускает. */
    val SPEAKING_PACKAGES = VOICE_PACKAGES + listOf(
        "com.seres.avm", "com.seres.phonelinkadapter", "com.huawei.maps.auto.app", "com.google.android.apps.maps", "com.waze", "ru.dublgis.dgismobile",
        "ru.yandex.yandexmaps", com.evolute.evodeck.core.assist.VoiceEntry.PKG_NAVI
    ).plus(com.evolute.evodeck.core.assist.VoiceEntry.ALICE_PACKAGES).distinct()

    /** Пакеты, чьи APK полезно приложить для разбора нативных хуков (если влезают в лимит). */
    val HOST_APKS = listOf(
        "com.seres.media.listen" to "host-media-listen",
        "com.android.systemui" to "host-systemui"
    )

    /** Срок одного шага: зависший `dumpsys` не съедает срок всей команды. */
    const val STEP_S = 7

    /** Имена, без которых не работают хуки и адаптеры: пакет → строки его dex. */
    val HOST_SYMBOLS = listOf(
        "com.seres.media.listen" to listOf(
            "Lcom/seres/media/common/app/PlayStateManager;", "Lcom/seres/media/common/app/state/PlayerState;",
            "Lcom/seres/multimediaservice/lib/data/MediaInfo;", "Landroidx/lifecycle/a0;", "Led/c;",
            "currentPlayMedia", "currentSource", "currentMinibarMedia", "playStateMap", "setMediaSource", "setCoverUrl"
        ),
        "com.android.systemui" to listOf("TopCarSystemBar", "BottomCarSystemBar"),
        "com.seres.publicadapter" to listOf(
            "Lcom/seres/adapter/PublicAdapterService2;", "Lcom/seres/adapter/ISeresPlatformAdapter;",
            "Lvendor/ts/automotive/vehicle/V1_0/VendorProperty;", "ID_IC_BRIGHTNESS"
        ),
        "com.seres.hvac" to listOf(
            "Lcom/seres/hvac/service/VoiceControlService;", "Lcom/seres/adapter/ISeresPlatformAdapter;", "ID_HVAC_TEMP_FL"
        )
    )

    private const val DIR = "/data/local/tmp/evodeck"
    private const val KEYS = "/data/local/tmp/evodeck-keys"
    private const val PIDS = "/dev/evodeck"
    private const val APP_FILES = "/data/user/0/com.evolute.evodeck/files"
    private const val APP_PREFS = "/data/user/0/com.evolute.evodeck/shared_prefs"

    /** Помощники системы. `settings get` на F515 виснет — читаем файл. */
    private const val VOICE_SETTINGS = "grep -aoE 'name=\"(voice_interaction_service|voice_recognition_service|assistant|assist_[a-z_]*)\" value=\"[^\"]*\"' " +
        "/data/system/users/0/settings_secure.xml 2>&1"

    fun extras(stamp: String): List<Extra> = listOf(
        // Прошивка и голос — первыми: если ADB пропадёт посреди сбора, остальное пропускается.
        Extra("device-info-$stamp.txt", infoCmd(), 12_000L),
        Extra("device-mute-$stamp.txt", muteCmd(), 28_000L, head = VoiceDiag::report),
        Extra("device-voice-$stamp.txt", wheelVoiceCmd(), 15_000L, com.evolute.evodeck.core.assist.AssistantState::explain),
        Extra("device-avas-$stamp.txt", avasCmd(), 25_000L),
        Extra("device-hooks-$stamp.txt", hookLogsCmd(), 12_000L),
        Extra("device-windows-$stamp.txt", windowsCmd(), 20_000L, head = ScreenDiag::report),
        Extra("device-backlight-$stamp.txt", backlightCmd(), 14_000L),
        Extra("device-keys-$stamp.txt", keysCmd(), 12_000L),
        Extra("device-hvac-$stamp.txt", hvacCmd(), 12_000L),
        Extra("device-crash-$stamp.txt", crashCmd(), 10_000L),
        Extra("device-logcat-$stamp.txt", logcatCmd(), 20_000L),
        Extra("device-tombstone-$stamp.txt", tombstoneCmd(), 12_000L),
        Extra("device-input-$stamp.txt", inputCmd(), 20_000L),
        // Список свойств и имена для хуков собирает само приложение: compat-*.txt (CompatRuntime).
        Extra("device-compat-$stamp.txt", compatCmd(), 20_000L, com.evolute.evodeck.core.compat.CompatRuntime::diagNote, head = StageFiles::explain),
        Extra("device-adas-$stamp.txt", adasCmd(), 20_000L, com.evolute.evodeck.core.adas.AdasPps::explain),
        Extra("modem-diag-$stamp.txt", com.evolute.evodeck.core.modem.ModemDiag.CMD, 12_000L),
        // Последними: самые долгие.
        Extra("device-speech-$stamp.txt", speechCmd(), 28_000L),
        Extra("device-speech-src-$stamp.txt", speechSourceCmd(), 28_000L)
    )

    /**
     * Ответ одной команды. [error] — почему сеанс оборвался (null — команда дошла до конца); [text] при этом — всё, что успело
     * прийти. [code] — код возврата, null — его не было. [broken] — пропала связь, а не вышел срок. [reopened] — соединение перед
     * командой пришлось открывать заново: через сколько и что изменилось.
     */
    data class Answer(
        val text: String, val code: Int? = 0, val error: String? = null, val ms: Long = 0,
        val broken: Boolean = false, val reopened: String? = null
    ) {
        /** Одной строкой для тех, кому нужен только текст. */
        fun plain(): String = when {
            error == null -> text
            text.isBlank() -> "err $error"
            else -> "$text\n(оборвано: $error)"
        }
    }

    /** Причина словами: у обрыва сеанса (`EOFException`) текста нет, и в пакет 27.12.2026 10:56 попало «err null». */
    fun why(t: Throwable): String = when {
        t is java.io.EOFException -> "ADB закрыл сеанс до конца команды (EOFException)"
        t is java.net.SocketTimeoutException -> "молчание дольше срока ADB (${t.message ?: "SocketTimeoutException"})"
        t.message.isNullOrBlank() -> t.javaClass.simpleName
        else -> "${t.javaClass.simpleName}: ${t.message}"
    }

    const val EXPIRED = "вышел срок команды"

    /** Читает вывод по кускам: обрыв или срок не выбрасывают то, что уже пришло. */
    fun read(deadline: Deadline, next: () -> dadb.AdbShellPacket): Answer {
        val t0 = System.nanoTime()
        val buf = java.io.ByteArrayOutputStream()
        fun answer(code: Int?, error: String?, broken: Boolean = false) =
            Answer(buf.toString("UTF-8"), code, error, (System.nanoTime() - t0) / 1_000_000L, broken)
        return try {
            var done: Answer? = null
            while (done == null) {
                if (deadline.expired) done = answer(null, EXPIRED)
                else when (val p = next()) {
                    is dadb.AdbShellPacket.Exit -> done = answer(p.payload.firstOrNull()?.toInt()?.and(0xff), null)
                    else -> buf.write(p.payload)
                }
            }
            done
        } catch (t: Throwable) {
            answer(null, why(t), broken = true)
        }
    }

    internal const val ALIVE = "evo-ok"
    const val ALIVE_CMD = "echo $ALIVE"
    /** Сорвалась быстро и без вывода — виноват, скорее всего, сеанс, а не команда: одна вторая попытка. */
    const val RETRY_MS = 4_000L
    /** Сбои при живом ADB: дальше сбор только тянул бы время. */
    const val FAILS_MAX = 4
    const val LOST_MAX_MS = 45_000L

    /** Ответ живого ADB: вторая проверка — через секунду, adbd мог перезапускаться. */
    private fun alive(sh: (String, Long) -> Answer, pause: (Long) -> Unit): Answer? {
        repeat(2) { n ->
            if (n > 0) pause(1_000L)
            ask(sh, ALIVE_CMD, 4_000L).let { if (it.error == null && it.text.trim() == ALIVE) return it }
        }
        return null
    }

    private fun ask(sh: (String, Long) -> Answer, cmd: String, ms: Long): Answer =
        runCatching { sh(cmd, ms) }.getOrElse { Answer("", null, why(it), broken = true) }

    internal fun sec(ms: Long) = "%.1f с".format(java.util.Locale.US, ms / 1000.0)

    /**
     * Выполняет [extras] через [sh] и складывает обезличенные файлы в [dir]. Сбой одной команды остальных не отменяет: проверяем,
     * жив ли ADB (соединение заново открывает [DiagAdb]), и идём дальше, а оборванную без единой строки пробуем ещё раз; не жив —
     * остальное пропускаем с причиной, иначе каждая ждала бы свой срок. Выполненное не повторяем. Чем кончилась каждая —
     * `device-collect-*.txt`.
     */
    fun collect(
        dir: File,
        stamp: String,
        ids: List<String>?,
        masked: String,
        pause: (Long) -> Unit = { Thread.sleep(it) },
        sh: (String, Long) -> Answer
    ): List<File> {
        if (ids == null) return emptyList()
        // Раньше всех, кому нужен evo.dex: в пакет должно попасть то, что лежало до починки.
        val dex = runCatching { EvoDexGuard.refreshForLogs() }.getOrNull()
        runCatching { com.evolute.evodeck.core.compat.CompatRuntime.refreshForLogs() }
        runCatching { com.evolute.evodeck.core.cluster.ClusterDimKeeper.refreshForLogs() }
        val out = ArrayList<File>()
        if (dex != null) out += DiagBundle.writeText(dir, "device-evodex-$stamp.txt", "$dex\n", ids, masked)
        val log = StringBuilder()
        var stop: String? = null
        var fails = 0
        var lost = 0L
        for (e in extras(stamp)) {
            if (stop != null) {
                out += DiagBundle.writeText(dir, e.name, "$SKIPPED\nпричина: $stop\n", ids, masked)
                log.append("${e.name}: пропущено\n")
                continue
            }
            var a = ask(sh, e.cmd, e.deadlineMs)
            var first: String? = null
            val links = ArrayList<String>()
            a.reopened?.let { links += it }
            if (a.error != null) {
                fails++
                lost += a.ms
                val up = alive(sh, pause)
                up?.reopened?.let { links += it }
                if (up == null) {
                    stop = "${e.name} — ${a.error}; после этого ADB не ответил"
                } else if (a.text.isBlank() && (a.broken || a.ms < RETRY_MS)) {
                    first = a.error
                    a = ask(sh, e.cmd, e.deadlineMs)
                    a.reopened?.let { links += it }
                    if (a.error != null) lost += a.ms
                }
                if (stop == null && a.error != null && (fails >= FAILS_MAX || lost >= LOST_MAX_MS)) {
                    stop = "слишком много сбоев ($fails, ${sec(lost)}), последний: ${e.name} — ${a.error}"
                }
            }
            out += DiagBundle.writeText(dir, e.name, body(e, a), ids, masked)
            log.append("${e.name}: ${sec(a.ms)} из ${e.deadlineMs / 1000}, код ${a.code ?: "нет"}, ${a.text.length} зн.")
            if (a.error != null) log.append(", ОБРЫВ: ${a.error}")
            if (first != null) log.append(", со второй попытки; первая: $first")
            if (links.isNotEmpty()) log.append(", связь: ${links.joinToString("; ")}")
            log.append('\n')
        }
        out += DiagBundle.writeText(dir, "device-collect-$stamp.txt", log.toString(), ids, masked)
        return out
    }

    /** Пустого файла не бывает: нет вывода — написано почему. */
    private fun body(e: Extra, a: Answer): String {
        val raw = a.text.trim()
        if (raw.isEmpty()) {
            return if (a.error != null) "(ошибка сбора) ${a.error}, через ${sec(a.ms)}\n"
            else "(пусто: команда отработала за ${sec(a.ms)} без вывода, код ${a.code ?: "нет"})\n"
        }
        val note = e.explain?.let { f -> runCatching { "\n=== расшифровка\n" + f(raw) }.getOrNull() }.orEmpty()
        val top = e.head?.let { f -> runCatching { f(raw) + "\n" }.getOrNull() }.orEmpty()
        val cut = if (a.error == null) "" else "\n(сбор оборван через ${sec(a.ms)}: ${a.error}; выше — всё, что успело прийти)\n"
        return "$top$raw\n$note$cut"
    }

    /**
     * Копирует base-APK медиа-хоста/SystemUI в [dir], если каждый ≤ [HOST_APK_MAX_BYTES],
     * а сумма ≤ [HOST_APK_TOTAL_MAX]. Это бинарники: их не пропускаем через текстовую
     * редакцию [DiagBundle], а кладём в пакет как есть (после маскировки остальных файлов).
     */
    fun collectHostApks(
        dir: File,
        stamp: String,
        ids: List<String>?,
        masked: String,
        sh: (String, Long) -> String
    ): List<File> {
        if (ids == null) return emptyList()
        val out = ArrayList<File>()
        val report = StringBuilder()
        var total = 0L
        for ((pkg, prefix) in HOST_APKS) {
            val max = minOf(HOST_APK_MAX_BYTES, HOST_APK_TOTAL_MAX - total)
            if (max < 1_000_000L) {
                report.append("$pkg: skip total_limit total=$total limit=$HOST_APK_TOTAL_MAX\n")
                continue
            }
            val pmPath = BinderCmd.line("pm path $pkg", 6) + " | head -1 | sed 's/^package://'"
            val rawOut = runCatching { sh(pmPath, 8_000L) }.getOrElse { "err ${it.message}" }
            val raw = rawOut.trim()
            val path = raw.lines().map { it.trim() }.firstOrNull { it.startsWith("/") }
            if (path == null) {
                report.append("$pkg: skip path_missing raw=${raw.take(160).replace('\n', ' ')}\n")
                continue
            }
            if (path.contains('\'')) {
                report.append("$pkg: skip bad_path path=$path\n")
                continue
            }
            val statOut = runCatching { sh("stat -c %s '$path' 2>/dev/null", 6_000L) }.getOrNull()?.trim()
            val size = statOut?.toLongOrNull()
            if (size == null || size <= 0L) {
                report.append("$pkg: skip stat_failed path=$path out=${statOut.orEmpty().take(120)}\n")
                continue
            }
            if (size > max) {
                report.append("$pkg: skip too_big path=$path size=$size limit=$max\n")
                continue
            }
            val dst = File(dir, "$prefix-$stamp.apk")
            val cmd = "cp '$path' '${dst.absolutePath}' && chmod 644 '${dst.absolutePath}'"
            val cpOut = runCatching { sh(cmd, 20_000L) }.getOrNull().orEmpty().trim()
            if (!dst.isFile || dst.length() != size) {
                val actual = if (dst.isFile) dst.length() else -1L
                runCatching { dst.delete() }
                report.append("$pkg: skip copy_failed path=$path size=$size actual=$actual out=${cpOut.take(160)}\n")
                continue
            }
            out += dst
            total += size
            report.append("$pkg: included file=${dst.name} path=$path size=$size total=$total\n")
        }
        if (report.isNotEmpty()) {
            out += DiagBundle.writeText(dir, "device-host-apks-$stamp.txt", report.toString(), ids, masked)
        }
        return out
    }

    /** Логи и heartbeat хуков: обложка (media.listen) и полосы/затемнение (SystemUI). */
    private fun hookLogsCmd(): String =
        "echo '=== uptime'; cat /proc/uptime; " +
            "for f in $DIR/logs/cover-apply.log $DIR/logs/coverhook.log " +
            "$DIR/logs/bardim-apply.log $DIR/logs/bardim-hook.log; do " +
            "echo \"=== \$f\"; if [ -f \"\$f\" ]; then tail -c $HOOK_MAX \"\$f\"; echo; " +
            "else echo '(нет)'; fi; done; " +
            "echo '=== states'; for f in $PIDS/cover.alive $PIDS/bardim.alive " +
            "$PIDS/barhide.state $DIR/run/cover.on $DIR/bar.dim; do " +
            "echo \"--- \$f\"; cat \"\$f\" 2>&1; echo; done; " +
            "echo '=== files'; ls -l $DIR $DIR/logs $PIDS 2>&1 | head -80; " +
            "echo '=== ps'; ps -A | grep -E 'EvoHvacDaemon|media\\.listen|systemui|evodeck' | grep -v grep; " +
            "echo '=== hook maps'; " +
            "for pid in \$(pidof com.seres.media.listen 2>/dev/null) \$(pidof com.android.systemui 2>/dev/null); do " +
            "echo \"pid=\$pid\"; grep -E 'evo-coverhook|evo-bardimhook' /proc/\$pid/maps 2>&1 | head -6; done"

    /**
     * Окна сверху вниз: чьё, тип, флаги, альфа, место и видимость; затем подсветка. По ним видно, что лежит выше
     * `EvoDeck/dim`. Начало файла — сводка [ScreenDiag].
     */
    private fun windowsCmd(): String =
        "echo '=== windows'; timeout -s KILL $STEP_S dumpsys window windows 2>/dev/null | " +
            "grep -E 'Window #|mAttrs=|fmt=|^ *fl=|package=|mDisplayId=|mFrame=| frame=|mHasSurface=|isOnScreen|" +
            "mViewVisibility=|mShownAlpha=|mCurrentFocus|mGlobalAlpha' | " +
            "sed -e 's/^ *//' -e 's/ mSession=.*//' | cut -c1-240 | head -700; " +
            "echo '=== power'; timeout -s KILL 4 dumpsys power 2>/dev/null | " +
            "grep -E '^ *(mWakefulness|mScreenBrightness[A-Za-z]*)='; " +
            "echo '=== display'; timeout -s KILL 4 dumpsys display 2>/dev/null | " +
            "grep -E '^ *(mScreenState|mState|mScreenBrightness|mCurrentScreenBrightness|mLastUserSetScreenBrightness[A-Za-z]*|mBrightnessReason)='"

    /**
     * Кто управляет подсветкой панели ГУ: `dumpsys display` на F515 её не знает. Служба питания вендора держит уровень и
     * отдельный выключатель, наши записи — в platform-adapter.log (время — мс эпохи). Только чтение. Строки службы — с
     * `| `, чтобы [ScreenDiag] не принял их за поля Android.
     */
    fun backlightCmd(): String =
        "echo '=== sysfs'; for f in /sys/class/backlight/*/brightness /sys/class/backlight/*/actual_brightness /sys/class/backlight/*/bl_power; do " +
            "[ -r \"\$f\" ] && echo \"\$f=\$(cat \"\$f\" 2>&1)\"; done; " +
            "echo '=== power service'; timeout -s KILL 3 dumpsys activity service com.ts.car.power/.PowerService 2>&1 | " +
            "grep -iE 'light|bright|screen|state|mode|no services' | sed 's/^ */| /' | cut -c1-200 | head -40; " +
            "echo '=== backlight logcat'; timeout -s KILL 5 logcat -d -b main -b system -t 20000 2>/dev/null | " +
            "grep -E 'getValue ID_(SETTING_LIGHT_IVI|DISPLAY_BRT|DISPLAY_SWITCH|IC_BRIGHTNESS)=|AutoDisplayManager|BrightnessSetFuns|ScreenLight|BackLight' | cut -c1-240 | tail -n 60; " +
            "echo '=== evodeck brightness'; grep -aE 'set ID_(SETTING_LIGHT_IVI|IC_BRIGHTNESS)' $APP_FILES/platform-adapter.log 2>/dev/null | tail -n 20; " +
            "echo '=== evodeck screen on/off'; grep -aE 'SCREEN_|init:' $APP_FILES/power.log 2>/dev/null | tail -n 20; true"

    const val SHOT_FILE = "/data/local/tmp/evo-screen.png"
    private const val SHOT_MARK = "--- base64"

    /**
     * Снимок экрана: строки `png <домен> rc=… size=… <stderr>`, затем base64. Не снялся из домена `su` — вторая попытка
     * из `shell` ([BinderCmd.PROBE]), как у остальных команд, которым в `su` не приходит ответ. Файл удаляет вызывающий.
     */
    fun shotCmd(): String {
        val note = "n=\$(wc -c < \$f 2>/dev/null | tr -d ' '); n=\${n:-0}; e=\$(echo \"\$e\" | tr '\\n' ' ' | cut -c1-120); "
        return "f=$SHOT_FILE; rm -f \$f; " +
            "e=\$(timeout -s KILL 10 screencap -p \$f 2>&1); r=\$?; $note echo \"png su rc=\$r size=\$n \$e\"; " +
            "if [ \"\$r\" != 0 ] || [ \"\$n\" = 0 ]; then ${BinderCmd.PROBE}if [ -n \"\$_b\" ]; then rm -f \$f; " +
            "e=\$( { timeout -s KILL 10 \$_b screencap -p > \$f; } 2>&1 ); r=\$?; $note echo \"png shell rc=\$r size=\$n \$e\"; fi; fi; " +
            "echo '$SHOT_MARK'; [ \"\$r\" = 0 ] && base64 \$f 2>/dev/null; true"
    }

    /** Ответ [shotCmd]: base64 (null — снимка нет) и строки о том, как он снимался. */
    fun parseShot(out: String): Pair<String?, String> {
        val head = out.substringBefore(SHOT_MARK)
        val how = head.lines().map { it.trim() }.filter { it.startsWith("png ") }
        val b64 = if (SHOT_MARK in out) out.substringAfter(SHOT_MARK).trim().ifEmpty { null } else null
        return b64 to how.joinToString("; ").ifEmpty { "нет ответа: ${head.trim().take(80)}" }
    }

    /** [parseShot] с причиной обрыва: недочитанный base64 дал бы испорченный PNG, поэтому такой снимок не берём. */
    fun shotAnswer(a: Answer): Pair<String?, String> {
        val (b64, how) = parseShot(a.text)
        return if (a.error == null) b64 to how else null to "$how; снимок не дочитан: ${a.error}"
    }

    /** Кнопки руля: агент EvoKeys, его лог/маркеры/вывод и SELinux-контекст процесса. */
    private fun keysCmd(): String =
        "echo '=== files'; ls -lZ $KEYS 2>&1; " +
            "for f in enabled active agent.pid agent.version voice; do echo \"\$f=\$(cat $KEYS/\$f 2>&1 | head -1)\"; done; " +
            "echo '=== agent.log'; tail -n 200 $KEYS/agent.log 2>&1; " +
            // Нажатия вытесняют из хвоста историю запусков: кто и когда звал on/off — отдельно.
            "echo '=== apply history'; grep -E '\\[apply\\]|start pid=|installed pid=|exit\$|error' $KEYS/agent.log 2>/dev/null | tail -n 60; " +
            "echo '=== evo-keys.out'; tail -c 16384 $DIR/run/evo-keys.out 2>&1; " +
            "echo '=== enforce'; getenforce 2>&1; " +
            "echo '=== ps'; ps -A | grep -iE 'evo-?keys|app_process' | grep -v grep; " +
            // Не pgrep -f: он ловит и сам `sh -c` этой диагностики. Только app_process ... EvoKeys run.
            // Кандидатов отбирает один grep: tr на каждый из ~400 процессов — это секунды тишины (как в AdbShell.stopOrphanScriptsCmd).
            "echo '=== agent proc'; for f in \$(grep -al EvoKeys /proc/[0-9]*/cmdline 2>/dev/null); do " +
            "c=\$( { tr '\\000' ' ' < \"\$f\"; } 2>/dev/null ); a0=\${c%% *}; " +
            "case \"\$a0\" in app_process*|*/app_process*) ;; *) continue ;; esac; " +
            "case \"\$c\" in *'EvoKeys run'*) ;; *) continue ;; esac; " +
            "p=\${f#/proc/}; p=\${p%/cmdline}; " +
            "echo \"pid=\$p ctx=\$(cat /proc/\$p/attr/current 2>&1)\"; " +
            "grep -E '^(Uid|Gid|Groups):' /proc/\$p/status 2>&1; " +
            "echo \"cmdline=\$c\"; done; " +
            "echo '=== dmesg'; dmesg | grep -iE 'EvoKeys|avc:.*shell|Untracked pid' | tail -40"

    /**
     * Кто отвечает на 231 (docs/WHEEL-KEYS.md §12): получатель, маршрут кнопки в input_policy, штатные помощники,
     * последние нажатия. `settings get` на F515 виснет — настройки читаем из файла.
     */
    private fun wheelVoiceCmd(): String =
        "echo '=== voice target'; grep -E 'voice_(target|package)' /data/user/0/com.evolute.evodeck/shared_prefs/evodeck_wheel.xml 2>&1; " +
            "echo '=== voice 231 route'; timeout -s KILL 4 dumpsys activity service com.core.system.service/.CoreSystemServer 2>/dev/null | " +
            "awk '/keycode: /{p=(\$NF==\"231\")} /(sceneType : |mKeyThroughMap)/{p=0} p||/sceneType: (508|517|521)\$/' | head -30; " +
            "echo '=== voice settings'; $VOICE_SETTINGS; " +
            // Служба, которая нажимает кнопку Навигатора: привязана, привязывается или упала.
            "echo '=== voice a11y'; timeout -s KILL 3 dumpsys accessibility 2>/dev/null | " +
            "grep -E 'attributes:[{]id=|(Bound|Enabled|Binding|Crashed) services:|Service[[]label=' | cut -c1-300 | head -20; " +
            "echo '=== voice packages'; grep -E '^(com\\.huawei\\.voice\\.car|com\\.seres\\.phonelinkadapter|com\\.ts\\.car\\.hardkeyadapter|ru\\.yandex\\.|com\\.yandex\\.)' " +
            "/data/system/packages.list 2>/dev/null | cut -d' ' -f1,2; ps -A -o PID,ETIME,NAME | grep -E 'huawei.voice|phonelinkadapter|hardkeyadapter' | grep -v grep; " +
            // Кнопка и звук — разные тумблеры: по одному маршруту не видно, что помощник отвечает молча.
            "echo '=== assistant'; echo \"active=\$(cat $KEYS/active 2>/dev/null)\"; echo \"voice=\$(cat $KEYS/voice 2>/dev/null)\"; " +
            "for k in f_wheel_remap f_mute_voice f_voice_keep_chosen; do echo \"\$k=\$(grep -oE \"name=.\$k. value=.[a-z]*\" $APP_PREFS/features.xml 2>/dev/null | grep -oE '[a-z]+\$')\"; done; " +
            "echo \"play_audio=\$(sed -n '/<pkg n=\"${MuteVoicePlan.TARGET}\">/,/<\\/pkg>/p' /data/system/appops.xml 2>/dev/null | " +
            "awk '/<pkg/{f=1} /<op n=\"${MuteVoicePlan.OP_NUM}\"/{m=\"3\"; if (match(\$0, /m=\"[0-9]+\"/)) m=substr(\$0, RSTART+3, RLENGTH-4)} END{print m != \"\" ? m : f ? \"3\" : \"?\"}')\"; " +
            "echo '=== voice agent'; grep -E ' voice |active \\[|-> Sera|sera: ' $KEYS/agent.log 2>/dev/null | tail -n 40; " +
            "echo '=== voice presses'; grep -E ' key=231 (SINGLE|LONG|held)' $KEYS/agent.log 2>/dev/null | tail -n 30; " +
            "timeout -s KILL 5 logcat -d -b main -b system -t 20000 2>/dev/null | grep -E 'KeyEventWakeUp|WakeupService|PLA\\.HardKey|SHOW_BT_SETTING' | " +
            "cut -c1-200 | tail -n 60"

    /**
     * Что глушит ассистента (docs/MUTE-VOICE.md, «Почему молчит ассистент»): тумблеры EvoDeck, право PLAY_AUDIO у всех, кто
     * говорит, фокус и плееры, помощники и библиотеки хуков, последние строки журналов. Коротко: разбирает [VoiceDiag].
     * Только чтение. Право спрашиваем у системы и читаем из файла: файл она пишет с опозданием. Первый зависший
     * `appops get` отменяет остальные — каждый ждал бы свои 3 с.
     */
    internal fun muteCmd(): String {
        val op = "op n=\"${MuteVoicePlan.OP_NUM}\"[^/>]*"
        return "echo '=== toggles'; grep -E 'f_mute_voice|f_voice_keep_chosen|f_car_voice_mute|car_voice_|mute_voice_prev_' $APP_PREFS/features.xml 2>&1; " +
            "echo '=== voice target'; grep -E 'voice_(target|package)' $APP_PREFS/evodeck_wheel.xml 2>&1; " +
            "echo '=== voice settings'; $VOICE_SETTINGS; " +
            "echo '=== appops ${MuteVoicePlan.OP}'; L=/data/system/packages.list; X=/data/system/appops.xml; P='${SPEAKING_PACKAGES.joinToString(" ")}'; " +
            "[ -r \$L ] || echo '${VoiceDiag.NO_LIST}'; " +
            "v=\$(sed -n 's/.*name=\"voice_package\">\\([A-Za-z0-9_.]*\\)<.*/\\1/p' $APP_PREFS/evodeck_wheel.xml 2>/dev/null); case \" \$P \" in *\" \$v \"*) v=;; esac; " +
            "${BinderCmd.PROBE}H=; for p in \$P \$v; do u=\$(grep \"^\$p \" \$L 2>/dev/null | head -1 | cut -d' ' -f2); [ -n \"\$u\" ] || continue; " +
            "if [ -n \"\$H\" ]; then r=-; o='не спрашивали: предыдущий запрос завис'; else " +
            "o=\$(${BinderCmd.part("appops get \$p ${MuteVoicePlan.OP}", 3)} </dev/null 2>&1); r=\$?; case \$r in 124|137) H=1;; esac; fi; " +
            "echo \"\$p uid=\$u pid=\$(pidof \$p 2>/dev/null | tr ' ' ',')\" " +
            "\"saved=[\$(sed -n \"/<pkg n=\\\"\$p\\\">/,/<\\/pkg>/p\" \$X 2>/dev/null | grep -o '$op' | head -1)]\" " +
            "\"saved_uid=[\$(sed -n \"/<uid n=\\\"\$u\\\">/,/<\\/uid>/p\" \$X 2>/dev/null | grep -o '$op' | head -1)]\" " +
            "\"rc=\$r live=[\$(echo \"\$o\" | tr '\\n' ' ' | cut -c1-200)]\"; done; " +
            "echo '=== helpers'; for s in ${MuteVoicePlan.HELPER} ${CarVoicePlan.AVM_SCRIPT}; do echo \"\$s: \$(sh $DIR/apply/\$s check 2>&1 | tail -n 1)\"; done; " +
            "for f in voice-mute.on avm-voice.on car-voice.on; do echo \"\$f=\$(cat $DIR/run/\$f 2>&1)\"; done; echo \"carvoice.alive=\$(cat $PIDS/carvoice.alive 2>&1 | cut -c1-400)\"; echo \"uptime=\$(cat /proc/uptime 2>&1)\"; " +
            "for q in \$(pgrep -f '[E]vo(Voice|Avm)Mute run' 2>/dev/null); do echo \"pid=\$q ctx=\$(tr -d '\\000' < /proc/\$q/attr/current 2>/dev/null) \$(tr '\\000' ' ' < /proc/\$q/cmdline 2>/dev/null | cut -c1-160)\"; done; " +
            "echo '=== hook maps'; for p in ${MuteVoicePlan.TARGET} com.seres.settings com.seres.avm; do for q in \$(pidof \$p 2>/dev/null); do " +
            "echo \"\$p pid=\$q \$(grep -oE '/data/local/tmp/[^ ]+' /proc/\$q/maps 2>&1 | sort | uniq -c | tr -s ' ' | tr '\\n' ';')\"; done; done; " +
            "U=\$(grep '^${MuteVoicePlan.TARGET} ' \$L 2>/dev/null | head -1 | cut -d' ' -f2); " +
            "{ timeout -s KILL 6 dumpsys audio 2>&1; echo \"evo-rc=\$?\"; } | awk -v U=\"\${U:-none}\" '$AUDIO_AWK'; " +
            "echo '=== car audio'; timeout -s KILL 4 dumpsys car_service --services CarAudioService 2>&1 | grep -iE 'mute|gain|group|context' | cut -c1-160 | head -50; " +
            "echo '=== mute-voice.log'; tail -n 12 $APP_FILES/mute-voice.log 2>&1 | cut -c1-300; " +
            "echo '=== car voice suppressed'; grep -aE 'подавлено| MUTE com.seres.avm' $APP_FILES/car-voice.log 2>/dev/null | tail -n 12 | cut -c1-160; " +
            "echo '=== car-voice.log'; tail -n 12 $APP_FILES/car-voice.log 2>&1 | cut -c1-300; " +
            "echo '=== logs/voice-mute.log'; tail -n 25 $DIR/logs/voice-mute.log 2>&1 | cut -c1-260; " +
            "echo '=== logs/car-voice.log'; $CAR_LOG | tail -n 15; " +
            "echo '=== logs/avm-voice.log'; tail -n 8 $DIR/logs/avm-voice.log 2>&1 | cut -c1-260; true"
    }

    /**
     * `dumpsys audio` за один проход: весь вывод — сотни КБ, в переменную shell или аргумент `printf` он на машине не влезет.
     * `U` — uid ассистента: его плееры и события нужны все, у остальных — только то, что играет.
     */
    private const val AUDIO_AWK = "/^evo-rc=/{rc=substr(\$0,8); next} {n+=length(\$0)+1} " +
        "/^ +source:.* -- pack:/{f[++nf]=substr(\$0,1,260); next} " +
        "/AudioPlaybackConfiguration piid/{if(index(\$0,\"u/pid:\" U \"/\")||/state:(started|paused)/){" +
        "sub(/^ *AudioPlaybackConfiguration /,\"\"); sub(/ tags= bundle=null/,\"\"); p[++np]=substr(\$0,1,220)} next} " +
        "/ducked players piids/{k=12} /^[0-9][0-9]-/{k=0} k>0{k--; if(NF)p[++np]=substr(\$0,1,160)} /muted player piids/{k=0} " +
        "/^- /{s=\"\"; m=\"?\"} /^- STREAM_/{s=\$2; sub(/:/,\"\",s)} /^ *Muted:/{m=\$2} " +
        "/^ *Current:/{if(s!=\"\"){\$1=\$1; v[++nv]=substr(s \" muted=\" m \" \" \$0,1,160)}} " +
        "/ringer mode muted streams|mMasterMute|mMode *=/{v[++nv]=substr(\$0,1,160)} " +
        "{i=index(\$0,\"uid/pid\"); if(i&&index(substr(\$0,i+8),U \"/\")==1)e[++ne]=substr(\$0,1,230)} " +
        "END{print \"dumpsys audio rc=\" rc \" size=\" n+0; " +
        "print \"=== audio focus\"; for(i=(nf>8?nf-7:1);i<=nf;i++)print f[i]; " +
        "print \"=== audio players\"; for(i=1;i<=np&&i<=60;i++)print p[i]; " +
        "print \"=== audio streams\"; for(i=1;i<=nv&&i<=40;i++)print v[i]; " +
        "print \"=== assistant events\"; for(i=(ne>40?ne-39:1);i<=ne;i++)print e[i]}"

    /** Журнал хука подсказок без строк загрузчика: из-за них в хвост не попадало главное. */
    private const val CAR_LOG = "grep -avE '^(remote_syscall|rs stop|libdl own|dlopen)' $DIR/logs/car-voice.log 2>&1 | cut -c1-260"

    /**
     * Доходят ли кнопки руля до ГУ (23.12.2026 17:13: зажигание выключено, приборка погасла, ГУ играет —
     * не работают даже громкость, которую EvoKeys не перехватывает): питание, сервисы ввода, следы в logcat.
     */
    private fun inputCmd(): String =
        "echo '=== power'; cat /proc/uptime; timeout -s KILL 4 dumpsys power 2>/dev/null | " +
            "grep -E 'mWakefulness=|mIsPowered=|mLastWakeTime=|mLastSleepTime=|Display Power: state=' | head -8; " +
            "for s in CarPowerManagementService CarInputService; do echo \"=== car_service \$s\"; " +
            "timeout -s KILL 5 dumpsys car_service --services \$s 2>&1 | cut -c1-200 | head -60; done; " +
            "echo '=== core system service'; timeout -s KILL 5 dumpsys activity service com.core.system.service/.CoreSystemServer 2>&1 | " +
            "grep -iE 'scene|key|policy|input' | cut -c1-200 | head -80; " +
            "echo '=== core pid'; ps -A -o PID,ETIME,NAME | grep -E 'com.core.system|com.ts.car|evodeck' | head -20; " +
            "echo '=== key logcat'; timeout -s KILL ${STEP_S - 1} logcat -d -b main -b system -t 20000 2>/dev/null | " +
            "grep -iE 'HardKey|CarInput|InputPolicy|CarPower|PowerStateListener|KEYCODE_' | cut -c1-240 | tail -200"

    /**
     * Кто говорит при включённом «Глушить голос штатного ассистента» (docs/MUTE-VOICE.md). Наблюдатель пишет каждое начало
     * речи с именем процесса; `dumpsys audio` хранит последние события плееров — фразу видно и через несколько минут.
     */
    private fun speechCmd(): String {
        val pkgs = VOICE_PACKAGES.joinToString("|") { it.replace(".", "\\.") }
        return "echo '=== helper'; sh $DIR/apply/${MuteVoicePlan.HELPER} check 2>&1; cat $DIR/run/voice-mute.on 2>&1; " +
            "tail -c $HOOK_MAX $DIR/logs/voice-mute.log 2>&1; tail -n 5 $DIR/run/voice-mute.out 2>&1; " +
            "echo '=== voice toggles'; grep -E 'f_mute_voice|f_car_voice_mute|car_voice_|mute_voice_prev_|f_voice_keep_chosen' $APP_PREFS/features.xml 2>&1; " +
            "grep -E 'voice_target|voice_package' $APP_PREFS/evodeck_wheel.xml 2>&1; " +
            "echo '=== mutes'; ${VoiceMutePlan.readCommand()}; " +
            "echo '=== car voice hook'; echo \"set=\$(cat $DIR/run/car-voice.on 2>&1)\"; cat /dev/evodeck/carvoice.alive 2>&1; " +
            "grep -c evo-carvoicehook /proc/\$(pidof com.seres.settings)/maps 2>&1; " +
            "grep -a ' voice 4' $DIR/logs/car-voice.log 2>/dev/null | tail -n 40; $CAR_LOG | tail -n 60; echo '=== car voice events'; sh $DIR/apply/${CarVoicePlan.SCRIPT} events 2>&1; " +
            "echo '=== avm voice'; sh $DIR/apply/${CarVoicePlan.AVM_SCRIPT} check 2>&1; cat $DIR/run/avm-voice.on 2>&1; " +
            "tail -c 6000 $DIR/logs/avm-voice.log 2>&1; tail -n 5 $DIR/run/avm-voice.out 2>&1; ps -A -o PID,ETIME,NAME | grep com.seres.avm; " +
            "echo '=== players now'; sh $DIR/apply/${MuteVoicePlan.HELPER} list 2>&1 | cut -c1-300 | head -80; " +
            "echo '=== packages'; grep -E '^($pkgs) ' /data/system/packages.list | cut -d' ' -f1,2; ps -A -o PID,USER,NAME | grep -E '$pkgs|tts|voice'; " +
            "echo '=== appops PLAY_AUDIO'; for p in ${VOICE_PACKAGES.joinToString(" ")}; do echo \"--- \$p\"; " +
            "sed -n \"/<pkg n=\\\"\$p\\\">/,/<\\/pkg>/p\" /data/system/appops.xml 2>/dev/null | grep 'op n=\"${MuteVoicePlan.OP_NUM}\"'; done; " +
            "echo '=== tts engine'; ${BinderCmd.PROBE}${BinderCmd.part("settings get secure tts_default_synth", 5)} </dev/null 2>&1; " +
            "echo '=== dumpsys audio'; timeout -s KILL 6 dumpsys audio 2>/dev/null | " +
            "grep -E 'piid|AudioPlaybackConfiguration|ducked|muted|requestAudioFocus|abandonAudioFocus|source:' | cut -c1-260 | tail -n 260"
    }

    /** То же со стороны AudioFlinger и самих Настроек: дорожки, имена файлов подсказок, вызовы TTS. */
    private fun speechSourceCmd(): String =
        "echo '=== audio_flinger'; timeout -s KILL 6 dumpsys media.audio_flinger 2>/dev/null | " +
            "grep -E 'Output thread|Tracks|Client\\(pid|^ +[A-Z]* *[0-9]+ +(yes|no) ' | cut -c1-220 | head -200; " +
            "echo '=== settings clips'; ${BinderCmd.PROBE}a=\$(${BinderCmd.part("pm path com.seres.settings", 5)} </dev/null 2>/dev/null | head -1 | sed 's/^package://'); " +
            "echo \"apk=\$a\"; [ -n \"\$a\" ] && timeout -s KILL 6 unzip -l \"\$a\" 2>/dev/null | grep -iE '\\.(ogg|mp3|wav|m4a|aac|pcm)\$' | awk '{print \$1, \$NF}' | head -300; " +
            "echo '=== logcat'; timeout -s KILL ${STEP_S - 1} logcat -d -b main -b system -t 20000 2>/dev/null | " +
            "grep -iE 'GlobalAdasTts|AutoVoiceManager|ttsSpeak|playAudioRequest|playNightLight|SoundPoolManager|TextToSpeech|AdasTts|SequentialAudioPlayer|AudioResourceAdapter' | cut -c1-240 | tail -n 150"

    /**
     * AVAS (docs/AVAS.md): тумблер, ключи настроек с их владельцем, доступ к HIDL, режим глазами `car_service` и кто
     * звал HAL. Только чтение. Состояние самого усилителя — в compat-values.txt и avas.log.
     */
    private fun avasCmd(): String =
        "echo '=== toggle'; grep -E 'f_avas_mute' $APP_PREFS/features.xml 2>&1; echo \"status=\$(cat $DIR/apply/status-avas_mute 2>&1)\"; " +
            "echo '=== settings'; grep -aoE '<setting [^>]*name=\"(setting_sound_avas_mode|android.car.ADAPTER/avas_mode)\"[^>]*' " +
            "/data/system/users/0/settings_global.xml 2>&1; " +
            "timeout -s KILL 3 dumpsys settings 2>/dev/null | grep -E 'name:[^ ]*avas_mode ' | cut -c1-200; " +
            "echo '=== hidl'; timeout -s KILL 7 sh $DIR/apply/${com.evolute.evodeck.core.avas.AvasBridge.SCRIPT} check 2>&1; " +
            "echo '=== car_service'; timeout -s KILL 5 sh $DIR/apply/evo-audio-apply.sh list 2>&1 | grep -E 'AVAS|FAIL'; " +
            "echo '=== avas-trace.log'; tail -c 12000 $DIR/logs/avas-trace.log 2>&1; " +
            "echo '=== logcat'; timeout -s KILL 5 logcat -d -v time -b main -b system 2>/dev/null | grep -i avas | grep -vi javas | cut -c1-220 | tail -n 80"

    /** Демон климата: его лог/состояние/версия, процесс, сервис и SELinux-отказы. */
    private fun hvacCmd(): String =
        "echo '=== files'; ls -l $DIR/hvac* 2>&1; " +
            "ls -l $APP_FILES/hvac* 2>&1; " +
            "echo '=== $APP_FILES/hvac.log'; tail -c $APP_HVAC_LOG_MAX $APP_FILES/hvac.log 2>&1; echo; " +
            "for f in $DIR/hvacd.log $DIR/hvacd.state $DIR/hvacd.version $DIR/hvacd.pid; do " +
            "echo \"=== \$f\"; if [ -f \"\$f\" ]; then tail -c $HVAC_LOG_MAX \"\$f\"; echo; " +
            "else echo '(нет)'; fi; done; " +
            "echo '=== pid'; p=\$(cat $DIR/hvacd.pid 2>/dev/null); echo \"pid=\$p\"; " +
            "if [ -n \"\$p\" ]; then tr '\\000' ' ' < /proc/\$p/cmdline 2>&1; echo; " +
            "head -8 /proc/\$p/status 2>&1; fi; " +
            "echo '=== enforce'; getenforce 2>&1; " +
            "echo '=== ps'; ps -A | grep -E 'EvoHvacDaemon|app_process' | grep -v grep; " +
            "echo '=== services'; timeout -s KILL 6 dumpsys activity services 2>/dev/null | grep -iE 'hvac|evodeck' | head -30; " +
            "echo '=== port 47654'; (netstat -tln 2>/dev/null || cat /proc/net/tcp 2>/dev/null) | " +
            "grep -E '47654|BA26' | head -5; " +
            "echo '=== avc'; dmesg | grep -iE 'avc:.*(hvac|evodeck|su|carservice)' | tail -60"

    /** Только crash-buffer (короткий вывод, успевает всегда). */
    private fun crashCmd(): String =
        "echo '=== crash buffer'; timeout -s KILL 6 logcat -d -b crash -t 400 2>&1"

    /** Отфильтрованный logcat по хукам/климату/падениям (ограничен `-t` и таймаутом). */
    private fun logcatCmd(): String =
        "echo '=== filtered logcat'; timeout -s KILL $STEP_S logcat -d -b main -b system -t 20000 2>/dev/null | " +
            "grep -iE 'media\\.listen|evo-coverhook|evo-bardim|barhide|bardim|EvoHvac|HvacDaemon|" +
            "AndroidRuntime|FATAL EXCEPTION|fatal signal|SIGABRT|tombstone|EvoDeck|EvoKeys|WheelKey' | " +
            "grep -v 'SeresLauncher solveMessage' | tail -n $CRASH_LINES 2>&1"

    /** Список tombstones и начало самого свежего текстового (без .pb). */
    private fun tombstoneCmd(): String =
        "echo '=== list'; ls -lt /data/tombstones 2>&1 | head -15; " +
            "f=\$(ls -t /data/tombstones 2>/dev/null | grep -v '\\.pb\$' | head -1); " +
            "if [ -n \"\$f\" ]; then echo \"=== newest: \$f\"; " +
            "head -c $TOMBSTONE_MAX \"/data/tombstones/\$f\" 2>&1; fi; true"

    /** Прошивка/сборка, версии ключевых пакетов и счётчик avc. */
    private fun infoCmd(): String {
        val props = listOf(
            "ro.build.fingerprint", "ro.build.display.id", "ro.build.version.incremental",
            "ro.build.date", "ro.build.version.release", "ro.build.version.sdk",
            "ro.vendor.build.fingerprint", "ro.vendor.build.version.incremental",
            "ro.system.build.fingerprint", "ro.product.build.fingerprint",
            "ro.odm.build.fingerprint", "ro.bootimage.build.fingerprint",
            "ro.boot.verifiedbootstate", "ro.boot.veritymode"
        ).joinToString(" ")
        val pkgs = listOf(
            "com.seres.media.listen", "com.android.systemui",
            "com.evolute.evodeck", "com.seres.engineeringmode"
        ).joinToString(" ")
        return "echo '=== kernel'; uname -a; " +
            "echo '=== build'; for p in $props; do echo \"\$p=\$(getprop \$p)\"; done; " +
            "echo '=== packages'; for p in $pkgs; do echo \"--- \$p\"; " +
            "timeout -s KILL 6 dumpsys package \$p 2>/dev/null | grep -E 'versionCode=|versionName=|codePath=|lastUpdateTime=' | head -6; done; " +
            "echo '=== avc'; (dmesg | grep -c 'avc:.*denied' || true)"
    }

    /**
     * Штатные помощники водителя: какие датчики есть и что сейчас видит приборка. В QNX только
     * чтение — `cat` без `?wait` (отдаёт объект и выходит), `ls`, `pidin`, хеш трёх файлов; один вход telnet, второй —
     * если первый не дал данных.
     */
    private fun adasCmd(): String {
        val pps = listOf("VehicleAdasWarn", "VehicleAdas", "AdasLampData", "AdasRadarData", "VehicleGauges")
        val hmi = com.evolute.evodeck.core.adas.AdasPps.HMI.keys.joinToString(" ") { "/bin/cluster/hmi/sai_clusterhmi/$it" }
        val qnx = pps.map { "cat /pps/vehicle/mcu2soc/$it" } +
            listOf("ls -l /pps/vehicle/mcu2soc", "pidin info", "pidin -p fcwd -f an", "ls -l /dev/shmem/fcwd /var/log/fcw", "ls -l $hmi", "openssl dgst -sha256 $hmi", "echo __END__")
        return "echo '=== config'; getprop | grep -E 'seres\\.platform\\.config\\..*(radar|camera|collision|cross|braking|lane|door\\.opening|blind|cruise|assistance|limit)'; " +
            "q() { ${EvoDex.SHELL_OK} || { echo 'evo.dex пуст или повреждён, QnxCmd не запускаю'; return 1; }; printf '${qnx.joinToString("") { "$it\\n" }}' | " +
            "CLASSPATH=${EvoDex.DEX} timeout -s KILL 6 \"\$@\" app_process /system/bin QnxCmd '' '' 5000 2>&1; }; " +
            "echo '=== qnx'; o=\$(q); echo \"\$o\"; " +
            "case \"\$o\" in *${com.evolute.evodeck.core.adas.AdasPps.WARN}*) ;; *) echo '=== qnx, домен shell'; q runcon ${BinderCmd.DOMAIN};; esac; true"
    }

    /** Что отличает одну прошивку от другой: версии всех пакетов вендора, файлы, наши версии, отказы SELinux. */
    private fun compatCmd(): String =
        "echo '=== vendor packages'; " +
            BinderCmd.line("pm list packages --show-versioncode", STEP_S) +
            " | grep -E 'package:(com\\.seres|com\\.ts\\.|com\\.android\\.systemui|com\\.evolute)' | sort; " +
            "echo '=== version props'; getprop | grep -iE '^\\[[^]]*(version|\\.ver|soft)[^]]*\\]' | " +
            "grep -viE 'serial|vin|imei|iccid|mac' | cut -c1-160 | head -60; " +
            "echo '=== files'; ls -lL /system/framework/vendor.ts.automotive.* /vendor/etc/data/install_config.json " +
            "/vendor/etc/data/ts_install_config.json /apex/com.android.art/lib64/libnativehelper.so 2>&1; " +
            "echo '=== install config'; grep -ohE '\"(installEnabled|adbEnabled)\"[^,}]*' " +
            "/vendor/etc/data/install_config.json /vendor/etc/data/ts_install_config.json 2>&1; " +
            "echo '=== evo.dex'; echo \"evo.dex size=\$(wc -c < $DIR/evo.dex 2>/dev/null) marker=\$(cut -c1-80 $DIR/evo.dex.version 2>/dev/null)\"; " +
            "echo '=== evodeck files'; cd $DIR 2>/dev/null && sha256sum evo.dex evo.dex.version apply/* bin/* agents/* kmod/* 2>/dev/null | " +
            "awk '{print substr(\$1,1,12), \$2}'; " +
            // Штатный адаптер сам пишет, какой ID стоит за его ключом. Только ключ и ID, без значений.
            "echo '=== adapter ids'; timeout -s KILL ${STEP_S - 1} logcat -d -b main -b system 2>/dev/null | " +
            "sed -n 's/.*\\(ID_[A-Z0-9_]*\\)[ =].*mPropertyId=\\(0x[0-9a-f]*\\).*/\\1 \\2/p' | sort -u | head -300; " +
            "echo '=== selinux'; getenforce; cat /proc/self/attr/current; echo; " +
            "echo '=== avc by kind'; dmesg | sed -n " +
            "'s/.*denied *{\\([^}]*\\)}.*scontext=\\([^ ]*\\) tcontext=\\([^ ]*\\) tclass=\\([^ ]*\\).*/\\1 \\2 -> \\3 \\4/p' | " +
            "sort | uniq -c | sort -rn | head -40"
}
