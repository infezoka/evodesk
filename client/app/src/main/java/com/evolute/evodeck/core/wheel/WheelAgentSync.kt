package com.evolute.evodeck.core.wheel

import android.content.Context
import com.evolute.evodeck.core.Applier
import com.evolute.evodeck.core.power.PowerGate

/**
 * Связь раскладки с агентом `evo-keys.js`:
 *
 * 1. [sync] пишет `/data/local/tmp/evodeck-keys/active` — коды, у которых есть хотя бы одно
 *    назначение (с учётом умолчаний). Агент перехватывает только их; остальные кнопки руля
 *    уходят штатному обработчику (круиз, телефон, громкость — как без EvoDeck). Снятие всех
 *    назначений кнопки (NONE) возвращает её штатной обработке сразу, без перезапуска.
 * 2. [guard] — «дотянуть» агента: тумблер включён, а агента в текущем pid
 *    `com.core.system.service` нет (ребут, на загрузке ADB поднялся поздно, хост перезапускался) —
 *    повторить `evo-keys-apply.sh on`. Зовётся из [WheelKeyService.ensure] и при старте сервиса.
 * 3. [seenCodes] — коды из `agent.log` (штатные `other key=` и перехваченные `key=`):
 *    редактор показывает их как кнопки, которые можно назначить.
 */
object WheelAgentSync {
    const val ACTIVE = WheelDiagnostics.KEYS_DIR + "/active"
    private const val GUARD_INTERVAL_MS = 60_000L
    private const val ADB_WAIT_TRIES = 12
    private const val ADB_WAIT_MS = 10_000L

    @Volatile private var lastGuardAt = 0L
    @Volatile private var guardRunning = false
    @Volatile private var lastSynced: String? = null
    @Volatile private var outdatedLogged: String? = null

    /** Коды с хотя бы одним ненулевым назначением — чистая функция (JVM-тест). */
    fun activeCodes(mapping: WheelMapping): List<Int> =
        mapping.keyCodes().filter { code ->
            WheelGesture.entries.any { !mapping.binding(code, it).isNone }
        }.sorted()

    /**
     * Текст файла `active`: `87` — перехват всех нажатий; `24:L` — только долгое (короткое агент
     * отдаёт штатно); `24:S` — только одно/двойное (долгое штатно).
     */
    fun activeText(mapping: WheelMapping): String = activeCodes(mapping).joinToString(" ") { code ->
        val short = !mapping.binding(code, WheelGesture.SINGLE).isNone ||
            !mapping.binding(code, WheelGesture.DOUBLE).isNone
        val long = !mapping.binding(code, WheelGesture.LONG).isNone
        when {
            short && long -> "$code"
            short -> "$code:S"
            else -> "$code:L"
        }
    }

    /** Содержимое `active`: кнопки, `nosera` (см. [WheelVoice.stockSera]) и «broadcast принимаю». */
    fun wireText(mapping: WheelMapping, voiceTarget: String): String = listOf(
        activeText(mapping),
        if (WheelVoice.stockSera(mapping, voiceTarget)) "" else NOSERA_TOKEN,
        // Токен «bcast»: этот EvoDeck принимает строки и broadcast'ом (WheelKeyService.ACTION_GESTURE)
        // — агент шлёт так, когда SELinux запрещает connectto в сокет. Старые агенты токены игнорируют.
        WheelKeyService.BCAST_TOKEN
    ).filter { it.isNotEmpty() }.joinToString(" ")

    const val NOSERA_TOKEN = "nosera"

    /**
     * Подменой файла, а не записью на месте: EvoKeys читает `active` раз в секунду и 27.12.2026 дважды застал его пустым —
     * перехват на секунду снимался, а нажатие 231 ушло бы Sera вместо выбранного приложения. EvoKeys каждый раз
     * открывает файл заново; метку SELinux новый файл получает от папки.
     */
    internal fun writeCommand(text: String, file: String = ACTIVE): String =
        "mkdir -p '${file.substringBeforeLast('/')}' 2>/dev/null; t='$file'.\$\$; " +
            "if printf '%s\\n' '$text' > \"\$t\" && chmod 644 \"\$t\" && mv -f \"\$t\" '$file'; then echo SYNC_OK; else rm -f \"\$t\"; fi"

    /**
     * Записать список в файл агента. Блокирующий (root shell) — звать не с main. По одному: смена получателя зовёт дважды, и
     * запись со старым выбором не должна прийти последней.
     */
    @Synchronized
    fun sync(ctx: Context, mapping: WheelMapping = WheelMappingStore(ctx).load()): Boolean {
        val text = activeText(mapping)
        val fileText = wireText(mapping, WheelVoice.target(ctx))
        val ok = runCatching {
            Applier.shell(ctx.applicationContext, writeCommand(fileText)).contains("SYNC_OK")
        }.getOrDefault(false)
        if (ok) {
            if (lastSynced != fileText) {
                WheelLog.add("агент: перехватываю коды [${text.ifEmpty { "нет" }}], остальные — штатно")
                WheelLog.add(
                    com.evolute.evodeck.core.assist.AssistantState.line(
                        WheelVoice.configuredLabel(ctx), NOSERA_TOKEN !in fileText.split(' '), WheelStatus.voiceState,
                        com.evolute.evodeck.core.MuteVoiceBridge.want(ctx)
                    )
                )
            }
            lastSynced = fileText
        } else {
            WheelStatus.lastError = "не записан список кнопок агента (нет root ADB?)"
        }
        return ok
    }

    /** [sync] в фоне — после сохранения раскладки в UI. */
    fun syncAsync(ctx: Context) {
        val app = ctx.applicationContext
        Thread({ sync(app) }, "evodeck-wheel-sync").apply { isDaemon = true }.start()
    }

    /**
     * Фоновая проверка агента (не чаще раза в минуту, без [force]). Ждёт root ADB до 2 минут:
     * на загрузке сервис стартует раньше ADB, а BootReceiver тогда пропускает тумблеры.
     */
    fun guard(ctx: Context, reason: String, force: Boolean = false) {
        val app = ctx.applicationContext
        if (!WheelKeyService.enabledInPrefs(app)) return
        val now = System.currentTimeMillis()
        if (guardRunning || (!force && now - lastGuardAt < GUARD_INTERVAL_MS)) return
        lastGuardAt = now
        guardRunning = true
        Thread({
            try {
                runGuard(app, reason)
            } catch (t: Throwable) {
                WheelStatus.lastError = "агент: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                lastGuardAt = System.currentTimeMillis()
                guardRunning = false
            }
        }, "evodeck-wheel-guard").apply { isDaemon = true }.start()
    }

    private fun runGuard(ctx: Context, reason: String) {
        if (!PowerGate.screenOnFlow.value) return
        var ready = false
        for (i in 0 until ADB_WAIT_TRIES) {
            if (!WheelKeyService.enabledInPrefs(ctx)) return
            if (!PowerGate.screenOnFlow.value) return
            if (Applier.adbReady(ctx)) { ready = true; break }
            Thread.sleep(ADB_WAIT_MS)
        }
        if (!ready) {
            WheelLog.add("агент ($reason): нет root ADB — не проверен")
            return
        }
        // Сначала проверяем: если агент уже на месте и версия совпадает — sync и всё.
        var st = residentState(ctx)
        if (st.current) {
            syncIfChanged(ctx)
            return
        }
        // Список — ДО запуска: новый помощник сразу знает, какие кнопки брать.
        sync(ctx)
        // Возможно, прямо сейчас EvoKeys запускает BootReceiver/тумблер: ждём, только пока скрипт работает.
        val until = System.currentTimeMillis() + RECHECK_MS
        do {
            Thread.sleep(POLL_MS)
            st = residentState(ctx)
            if (st.current) return
        } while (st.applying && System.currentTimeMillis() < until)
        // Повторы — здесь же: следующая проверка хранителя только через минуту, всё это время кнопки молчат.
        var failed = 0
        while (true) {
            if (!WheelKeyService.enabledInPrefs(ctx) || !PowerGate.screenOnFlow.value) return
            WheelLog.add("агент ($reason): нет EvoKeys (маркер ${st.marker.ifEmpty { "—" }}), запускаю")
            val out = runCatching {
                resultLine(Applier.applyScript(ctx, "evo-keys-apply.sh", "on", callerTag(reason)))
            }.getOrElse { "ошибка: ${it.message ?: it.javaClass.simpleName}" }
            WheelLog.add("агент ($reason): ${out.take(120)}")
            if (out.startsWith("APPLY_OK") || out.startsWith("APPLY_SKIP")) return
            failed++
            val pause = retryDelayMs(failed) ?: return
            WheelLog.add("агент ($reason): повтор $failed через ${pause / 1000} с")
            Thread.sleep(pause)
            st = residentState(ctx)
            if (st.current) return
        }
    }

    /** Источник вызова для agent.log (`from=`): только латиница, скрипт остальное вырезает. */
    internal fun callerTag(reason: String): String = if (reason == "ensure") "guard-ensure" else "guard-service"

    /** Итог скрипта — строка APPLY_*, а не последняя: stderr приходит в конец вывода и закрывал бы её. */
    internal fun resultLine(out: String): String {
        val lines = out.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return lines.lastOrNull { it.startsWith("APPLY_") } ?: lines.lastOrNull() ?: "нет ответа скрипта"
    }

    /** Пауза перед повтором после [failed] неудач подряд; null — хватит, дальше раз в минуту хранителем. */
    internal fun retryDelayMs(failed: Int): Long? = RETRY_MS.getOrNull(failed - 1)

    private val RETRY_MS = listOf(3_000L, 5_000L, 10_000L)
    private const val POLL_MS = 2_000L

    private fun syncIfChanged(ctx: Context) {
        val text = wireText(WheelMappingStore(ctx).load(), WheelVoice.target(ctx))
        if (text == lastSynced) return
        sync(ctx)
    }

    private const val RECHECK_MS = 15_000L

    /** Версия помощника EvoKeys (native/src/EvoKeys.java); пишется в agent.version. */
    const val AGENT_VERSION = "EVO_KEYS_AGENT_VERSION=j6"
    private val VERSION_RX = Regex("EVO_KEYS_AGENT_VERSION=[0-9A-Za-z._-]+")

    /**
     * Маркер agent.pid, pid живого процесса EvoKeys, версия из agent.version и ожидаемая
     * версия. current — маркер совпадает с живым EvoKeys и версия актуальна.
     */
    internal data class Resident(val marker: String, val pid: String, val have: String, val want: String,
        /** Сейчас работает evo-keys-apply.sh: его запустил кто-то другой. */
        val applying: Boolean = false) {
        val current: Boolean get() = marker.isNotEmpty() && marker == pid && have == want
    }

    private fun residentState(ctx: Context): Resident {
        val d = WheelDiagnostics.KEYS_DIR
        val state = runCatching {
            Applier.shell(
                ctx,
                "m=\$(cat $d/agent.pid 2>/dev/null); " +
                    "if [ -n \"\$m\" ] && tr '\\000' ' ' < /proc/\$m/cmdline 2>/dev/null | grep -q 'EvoKeys run'; " +
                    "then p=\$m; else p=; fi; " +
                    "echo \"m=\$m p=\$p h=\$(head -n 1 $d/agent.version 2>/dev/null) w=$AGENT_VERSION a=\$(pgrep -f '[e]vo-keys-apply.sh' 2>/dev/null | wc -l)\""
            )
        }.getOrDefault("")
        return parseResident(state)
    }

    internal fun parseResident(state: String): Resident {
        val marker = Regex("m=(\\d*)").find(state)?.groupValues?.get(1).orEmpty()
        val pid = Regex("p=(\\d*)").find(state)?.groupValues?.get(1).orEmpty()
        val have = Regex("h=(\\S*)").find(state)?.groupValues?.get(1)?.let { VERSION_RX.find(it)?.value }.orEmpty()
        val want = Regex("w=(\\S*)").find(state)?.groupValues?.get(1)?.let { VERSION_RX.find(it)?.value }.orEmpty()
        return Resident(marker, pid, have, want, (Regex("\\ba=(\\d+)").find(state)?.groupValues?.get(1)?.toIntOrNull() ?: 0) > 0)
    }

    /** Коды, которые агент видел (журнал `agent.log` из [WheelDiagnostics.readRoot]). */
    fun seenCodes(agentLog: List<String>): List<Int> {
        val rx = Regex("(?:^|\\s)(?:other )?key=(\\d{1,3})\\b")
        return agentLog.mapNotNull { line -> rx.find(line)?.groupValues?.get(1)?.toIntOrNull() }
            .filter { it in 1..999 }
            .distinct()
            .sorted()
    }

    /** Полный список кодов из agent.log (весь файл, не хвост) — для кнопки «Найти нажатые». */
    fun readSeen(ctx: Context): List<Int> = runCatching {
        val out = Applier.shell(
            ctx.applicationContext,
            "grep -oE 'key=[0-9]+' ${WheelDiagnostics.KEYS_DIR}/agent.log 2>/dev/null | sort -u"
        )
        seenCodes(out.lines().map { " $it" })
    }.getOrDefault(emptyList())
}
