package com.evolute.evodeck.core.speedup

/**
 * Когда [SpeedupKeep] проверяет и чинит speedup — без Android, для JVM-тестов.
 *
 * Чинить — значит остановить чужое приложение, поэтому:
 * - первые [MIN_UPTIME_MS] после загрузки не трогаем: оно ещё выполняет свой bootStart;
 * - пока жив его BootService (`booting=1`), не останавливаем: один раз поднимаем watchdog и
 *   перепроверяем каждые [BOOTING_MS]. Автозапуск кончился, а расхождение осталось — это и есть
 *   подтверждение, вторую паузу не ждём;
 * - иначе нужны две одинаковые находки подряд с паузой не меньше [CONFIRM_MS];
 * - починок с остановкой приложения (active ≠ boot) — не больше [MAX_REPAIRS] за загрузку
 *   (boot берётся из строки `SPEEDUP_DRIFT boot=…`), дальше только проверки раз в [GIVE_UP_MS];
 * - зависшие команды самого ускорителя (`stuck=N`) снимаем сразу и перепроверяем через [STUCK_MS]: на другие правила
 *   это не влияет, приложение не останавливается;
 * - идёт операция по его кнопке (`op=1`) — ждём, а после неё нужны снова две находки: свою запись
 *   приложение делает уже после скрипта;
 * - паузы после ошибки и по лимиту откладывают только починку ([holdUntil]): смотрим всё равно раз в [WATCH_MS],
 *   иначе зависшую кнопку заметили бы через час;
 * - после ошибки пауза растёт ([BACKOFF_MS]); если непригодны сами исходные данные
 *   ([PERMANENT]) — пауза [PERMANENT_BACKOFF_MS]: файл могли поправить, а процесс
 *   EvoDeck живёт много загрузок, поэтому не «навсегда».
 */
class SpeedupKeepPolicy {

    enum class Kind { OK, SKIP, DRIFT, FAIL }

    data class Outcome(val kind: Kind, val line: String)

    private var nextAt = 0L
    /** До этого времени не чиним, только смотрим. */
    private var holdUntil = 0L
    private var noticeAt = -NOTICE_MS
    private var fails = 0
    private var drift = ""
    private var driftAt = 0L
    private var wasBooting = false
    private var watchBoot = ""
    private var repairsBoot = ""
    private var repairs = 0

    /** Пора ли проверять. [now] — мс от загрузки. */
    @Synchronized
    fun due(now: Long): Boolean = now >= MIN_UPTIME_MS && now >= nextAt

    /**
     * Учитывает результат шага.
     * @return true, если расхождение подтверждено и пора чинить (`ensure`)
     */
    @Synchronized
    fun record(o: Outcome, now: Long): Boolean {
        if (stuckOrReaped(o)) {
            nextAt = now + STUCK_MS
            return field(o.line, "stuck") != null
        }
        // Скрипт ответил, а починка отложена: расхождение и та же ошибка срок не меняют.
        val noAnswer = o.line.startsWith("$FAIL run:")
        if (now < holdUntil && (o.kind == Kind.DRIFT || o.kind == Kind.FAIL && !noAnswer)) {
            nextAt = now + WATCH_MS
            return false
        }
        val prev = drift
        drift = ""
        if (o.kind == Kind.DRIFT && field(o.line, "op") == "1") {
            wasBooting = false
            nextAt = now + BOOTING_MS
            return false
        }
        if (o.kind == Kind.DRIFT && field(o.line, "booting") == "1") {
            wasBooting = true
            nextAt = now + BOOTING_MS
            val boot = field(o.line, "boot").orEmpty()
            if (field(o.line, "watch") != "0" || boot == watchBoot) return false
            watchBoot = boot
            return true
        }
        val bootEnded = wasBooting
        wasBooting = false
        when (o.kind) {
            Kind.OK, Kind.SKIP -> {
                fails = 0
                holdUntil = 0L
                // Приложение на месте: его кнопка может зависнуть в любой момент, и первое «Включить» тоже.
                nextAt = now + if (RARE.any { o.line.startsWith("SPEEDUP_SKIP $it") }) INTERVAL_MS else WATCH_MS
            }
            Kind.DRIFT -> {
                drift = o.line
                if (bootEnded || prev == o.line && now - driftAt >= CONFIRM_MS) {
                    drift = ""
                    if (!allowRepair(o.line)) {
                        holdUntil = now + GIVE_UP_MS
                        nextAt = now + WATCH_MS
                        return false
                    }
                    nextAt = now
                    return true
                }
                if (prev != o.line) driftAt = now
                nextAt = driftAt + CONFIRM_MS
            }
            Kind.FAIL -> {
                fails++
                val pause = if (PERMANENT.any { o.line.startsWith("$FAIL $it") }) PERMANENT_BACKOFF_MS
                else BACKOFF_MS[(fails - 1).coerceAtMost(BACKOFF_MS.size - 1)]
                // Нет ответа скрипта (ADB не поднят, срок вышел) — и смотреть нечем: ждём всю паузу.
                if (noAnswer) nextAt = now + pause
                else {
                    holdUntil = now + pause
                    nextAt = now + minOf(pause, WATCH_MS)
                }
            }
        }
        return false
    }

    /** Можно ли снова сказать о снятой команде: если они виснут подряд, журнал и экран не засоряем. */
    @Synchronized
    fun notice(now: Long): Boolean {
        if (now - noticeAt < NOTICE_MS) return false
        noticeAt = now
        return true
    }

    /** Починка без force-stop (active = boot) не ограничена; с ним — [MAX_REPAIRS] за загрузку. */
    private fun allowRepair(line: String): Boolean {
        val boot = field(line, "boot") ?: return true
        val active = field(line, "active")
        if (active == boot) return true
        if (boot != repairsBoot) {
            repairsBoot = boot
            repairs = 0
        }
        if (repairs >= MAX_REPAIRS) return false
        repairs++
        return true
    }

    companion object {
        const val MIN_UPTIME_MS = 90_000L
        const val CONFIRM_MS = 60_000L
        /** Пауза между проверками, пока ускоритель сам стартует. */
        const val BOOTING_MS = 30_000L
        const val INTERVAL_MS = 5 * 60_000L
        /**
         * Ускоритель установлен: одна короткая проверка на шаг хранителя. Меньше его шага (60 с): срок считается от
         * конца проверки, и при равных числах каждый второй шаг пропускался бы.
         */
        const val WATCH_MS = 50_000L
        /** Смотреть не за чем: ускорителя нет или система ещё не готова. */
        private val RARE = listOf("no app", "no boot_count")
        /**
         * Следующая зависшая команда появляется сразу за снятой: их бывает до пяти подряд. Больше HUNG_S (20 с) в
         * скрипте: раньше этого она ещё не считается зависшей, и заход кончился бы на первой же.
         */
        const val STUCK_MS = 22_000L
        /** О снятых командах говорим не чаще. */
        const val NOTICE_MS = 5 * 60_000L
        val BACKOFF_MS = longArrayOf(60_000L, 5 * 60_000L, 15 * 60_000L)
        /** Исходные данные непригодны: проверяем снова не раньше чем через час. */
        const val PERMANENT_BACKOFF_MS = 60 * 60_000L
        /** Починок с остановкой приложения за одну загрузку. */
        const val MAX_REPAIRS = 2
        /** Лимит починок исчерпан: только редкая проверка. */
        const val GIVE_UP_MS = 60 * 60_000L

        /** ensure снял зависшие команды и больше ничего не делал. */
        fun reaped(o: Outcome): Boolean = o.kind == Kind.DRIFT && field(o.line, "reaped") != null

        fun stuckOrReaped(o: Outcome): Boolean =
            o.kind == Kind.DRIFT && (field(o.line, "stuck") ?: field(o.line, "reaped")) != null

        /** Экран ускорителя впереди: человек ждёт ответа кнопки. */
        fun inFront(o: Outcome): Boolean = field(o.line, "front") == "1"

        const val REAPED_TEXT = "Ускоритель карт: его команда зависла, EvoDeck её снял. Подождите минуту; " +
            "если написано «не включено» или «не завершена» — нажмите кнопку ещё раз."

        /** Пояснение к строке скрипта для журнала; null — строка понятна сама или о ней сообщают отдельно. */
        fun explain(o: Outcome): String? {
            val l = o.line
            return when {
                l.startsWith("SPEEDUP_SKIP user off") ->
                    "ускоритель выключен его кнопкой «Выключить» до перезагрузки; EvoDeck не вмешивается, включить — «Включить» в нём"
                l.startsWith("SPEEDUP_SKIP status off") -> "ускорение выключено в ускорителе; EvoDeck не вмешивается"
                field(l, "op") == "1" -> "ускоритель выполняет операцию — ждём, не мешаем"
                field(l, "booting") == "1" -> "ускоритель ещё запускается сам (до 6 минут после загрузки), кнопки могут не отвечать"
                o.kind == Kind.OK -> "запуск ускорителя доделан"
                l.startsWith("$FAIL stop") -> "ускоритель не удалось остановить для починки, настройки не тронуты"
                l.startsWith("$FAIL nowatch") -> "файлы ускорителя ещё не установлены: откройте его и нажмите «Включить»"
                l.startsWith("$FAIL services") -> "служба ускорителя не запустилась: откройте его вручную"
                l.startsWith("$FAIL run:") -> "проверка ускорителя не выполнена: нет ответа ADB или вышел срок"
                else -> null
            }
        }

        private const val FAIL = "SPEEDUP_FAIL"
        /** Причины отказа до force-stop: повтор вскоре даст то же самое (stop — не здесь, он с backoff). */
        val PERMANENT = listOf("active", "prefs", "nowatch", "usage")

        private fun field(line: String, name: String): String? =
            Regex("(?:^|\\s)$name=(-?\\d+)(?:\\s|$)").find(line)?.groupValues?.get(1)

        /**
         * Последняя строка `SPEEDUP_*` из вывода скрипта или из текста исключения: при
         * ненулевом коде [com.evolute.evodeck.core.AdbShell.apply] кладёт её в сообщение.
         * Нет такой строки (ADB не поднят, скрипт не дошёл до конца) — тоже ошибка.
         */
        fun parse(text: String): Outcome {
            val line = text.lines().mapNotNull { l ->
                l.indexOf("SPEEDUP_").takeIf { it >= 0 }?.let { l.substring(it).trim() }
            }.lastOrNull() ?: return Outcome(Kind.FAIL, "$FAIL run: ${text.trim().take(120)}")
            val kind = when (line.substringBefore(' ')) {
                "SPEEDUP_OK" -> Kind.OK
                "SPEEDUP_SKIP" -> Kind.SKIP
                "SPEEDUP_DRIFT" -> Kind.DRIFT
                else -> Kind.FAIL
            }
            return Outcome(kind, line)
        }
    }
}
