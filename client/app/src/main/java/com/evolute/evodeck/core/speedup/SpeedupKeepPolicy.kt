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
 * - зависшие команды самого ускорителя ([Kind.STUCK]) снимаем сразу и перепроверяем через [STUCK_MS]. Приложение тут же
 *   идёт дальше и само меняет состояние, поэтому прежняя находка больше не в счёт, и конец его автозапуска тоже: снова нужны две;
 * - попытку тратит только починка, которая дошла до остановки приложения ([stopped]): отложил, увидел операцию или снял
 *   зависшую команду вместо неё сам скрипт — попытка возвращается;
 * - его экран впереди (`front=1`) — починка с остановкой ждёт и попыток не тратит, только поднимаем watchdog. Экран
 *   закрыли — чиним при первой же проверке, если расхождение то же;
 * - идёт операция по его кнопке или его команда (`op=1`) — ждём, а после неё нужны снова две находки: свою запись
 *   приложение делает уже после скрипта;
 * - паузы после ошибки и по лимиту откладывают только починку ([holdUntil]): смотрим всё равно раз в [WATCH_MS],
 *   иначе зависшую кнопку заметили бы через час;
 * - после ошибки пауза растёт ([BACKOFF_MS]); если непригодны сами исходные данные
 *   ([PERMANENT]) — пауза [PERMANENT_BACKOFF_MS]: файл могли поправить, а процесс
 *   EvoDeck живёт много загрузок, поэтому не «навсегда».
 */
class SpeedupKeepPolicy {

    enum class Kind { OK, SKIP, DRIFT, STUCK, REAPED, FAIL }

    /** Режимы скрипта, которые что-то меняют. */
    enum class Mode(val arg: String) { REAP("reap"), WATCH("watch"), ENSURE("ensure") }

    data class Outcome(val kind: Kind, val line: String)

    private var nextAt = 0L
    /** До этого времени не чиним, только смотрим. */
    private var holdUntil = 0L
    private var noticeAt = -NOTICE_MS
    private var toasted = false
    private var toastBoot: Int? = null
    private var reapedTotal = 0
    private val reapedKinds = LinkedHashSet<String>()
    private var explained = false
    private var journaled = ""
    private var fails = 0
    private var drift = ""
    private var driftAt = 0L
    private var wasBooting = false
    private var watchBoot = ""
    private var repairsBoot = ""
    private var repairs = 0
    /** Последняя разрешённая починка засчитана в [repairs]: не дойдёт до остановки приложения — вернём. */
    private var charged = false
    /** Последним разрешили только watchdog ([Mode.WATCH]): не дойдёт до него — попробуем снова. */
    private var watching = false
    private var frontWatchAt = -INTERVAL_MS

    /** Пора ли проверять. [now] — мс от загрузки. */
    @Synchronized
    fun due(now: Long): Boolean = now >= MIN_UPTIME_MS && now >= nextAt

    /**
     * Учитывает результат шага.
     * @return true — пора действовать: снять зависшее, поднять watchdog или чинить подтверждённое расхождение ([mode])
     */
    @Synchronized
    fun record(o: Outcome, now: Long): Boolean {
        val act = decide(o, now)
        // На его экране ждут ответа кнопки или команда ещё может зависнуть: полную паузу не выдерживаем.
        if (inFront(o) || pending(o)) nextAt = minOf(nextAt, now + STUCK_MS)
        return act
    }

    private fun decide(o: Outcome, now: Long): Boolean {
        val waiting = isWaiting(o)
        if (charged && !stopped(o)) repairs--
        charged = false
        if (watching && (stuckOrReaped(o) || field(o.line, "op") == "1")) {
            watchBoot = ""
            frontWatchAt = -INTERVAL_MS
        }
        watching = false
        if (stuckOrReaped(o)) {
            drift = ""
            wasBooting = false
            nextAt = now + STUCK_MS
            return o.kind == Kind.STUCK
        }
        // Скрипт ответил, а починка отложена: расхождение и та же ошибка срок не меняют.
        val noAnswer = o.line.startsWith("$FAIL run:")
        if (now < holdUntil && (o.kind == Kind.DRIFT || o.kind == Kind.FAIL && !noAnswer)) {
            nextAt = now + WATCH_MS
            return false
        }
        val prev = drift
        drift = ""
        if (waiting) {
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
            watching = true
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
                val deferred = field(o.line, "deferred") == "1"
                drift = state(o).replace(DEFERRED, "")
                // Конец его автозапуска и отложенная починка — уже подтверждённые находки.
                if (bootEnded || deferred) driftAt = now - CONFIRM_MS
                else if (prev != drift) driftAt = now
                if (deferred) {
                    nextAt = now + STUCK_MS
                    return false
                }
                if (now - driftAt < CONFIRM_MS) {
                    nextAt = driftAt + CONFIRM_MS
                    return false
                }
                if (inFront(o) && stopsApp(o.line)) {
                    nextAt = now + WATCH_MS
                    if (field(o.line, "watch") != "0" || now - frontWatchAt < INTERVAL_MS) return false
                    frontWatchAt = now
                    watching = true
                    return true
                }
                drift = ""
                if (!allowRepair(o.line)) {
                    holdUntil = now + GIVE_UP_MS
                    nextAt = now + WATCH_MS
                    return false
                }
                nextAt = now
                return true
            }
            Kind.STUCK, Kind.REAPED -> Unit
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

    /**
     * Строка журнала о снятых командах [o]: какие и сколько. null — недавно уже писали; пропущенное войдёт в следующую строку.
     * Полное пояснение — только в первой.
     */
    @Synchronized
    fun reapedLine(o: Outcome, now: Long): String? {
        reapedTotal += field(o.line, "n")?.toIntOrNull() ?: 0
        KINDS.find(o.line)?.let { reapedKinds += it.groupValues[1].split(',') }
        if (now - noticeAt < NOTICE_MS) return null
        noticeAt = now
        val line = "speedup: сняты зависшие команды ускорителя (${reapedKinds.joinToString(", ")}), всего с запуска EvoDeck: $reapedTotal"
        reapedKinds.clear()
        if (explained) return line
        explained = true
        return "$line — $REAPED_WHY"
    }

    /**
     * Показать ли сообщение на экране: одно за загрузку, дальше — только журнал. [boot] — номер загрузки (null — система не отдала,
     * тогда одно за процесс), [shown] — загрузка, в которую его уже показывали.
     */
    @Synchronized
    fun toast(boot: Int?, shown: Int): Boolean {
        if (toasted && (boot == null || boot == toastBoot) || boot != null && boot == shown) return false
        toasted = true
        toastBoot = boot
        return true
    }

    /**
     * Строка для общего журнала; null — писать нечего. О снятых командах сообщают отдельно, и прежнюю находку они не обновляют: иначе
     * при нескольких зависших подряд одно и то же расхождение писалось бы после каждой.
     */
    @Synchronized
    fun journal(o: Outcome): String? {
        if (stuckOrReaped(o)) return null
        val why = explain(o)
        val text = if (o.kind == Kind.SKIP && why == null) "" else "speedup: ${o.line}" + if (why == null) "" else " — $why"
        val same = state(o) + why
        if (same == journaled) return null
        journaled = same
        return text.ifEmpty { null }
    }

    /** Починка без force-stop (active = boot) не ограничена; с ним — [MAX_REPAIRS] за загрузку. */
    private fun allowRepair(line: String): Boolean {
        val boot = field(line, "boot") ?: return true
        if (!stopsApp(line)) return true
        if (boot != repairsBoot) {
            repairsBoot = boot
            repairs = 0
        }
        if (repairs >= MAX_REPAIRS) return false
        repairs++
        charged = true
        return true
    }

    companion object {
        const val MIN_UPTIME_MS = 90_000L
        const val CONFIRM_MS = 60_000L
        /** Пауза между проверками, пока ускоритель сам стартует. */
        const val BOOTING_MS = 30_000L
        const val INTERVAL_MS = 5 * 60_000L
        /**
         * Ускоритель установлен: одна короткая проверка на шаг хранителя. Меньше его шага (60 с), а срок [SpeedupKeep] считает
         * от начала проверки: иначе долгая проверка под нагрузкой съела бы следующий шаг.
         */
        const val WATCH_MS = 50_000L
        /** Смотреть не за чем: ускорителя нет или система ещё не готова. */
        private val RARE = listOf("no app", "no boot_count")
        /**
         * Следующая зависшая команда появляется сразу за снятой: их бывает несколько подряд. Больше HUNG_S (6 с) в
         * скрипте: раньше этого она ещё не считается зависшей, и заход кончился бы на первой же. Шаг короткий,
         * чтобы экран ускорителя «Проверяю состояние…» не висел минутами.
         */
        const val STUCK_MS = 8_000L
        /** О снятых командах пишем в журнал не чаще. */
        const val NOTICE_MS = 5 * 60_000L
        val BACKOFF_MS = longArrayOf(60_000L, 5 * 60_000L, 15 * 60_000L)
        /** Исходные данные непригодны: проверяем снова не раньше чем через час. */
        const val PERMANENT_BACKOFF_MS = 60 * 60_000L
        /** Починок с остановкой приложения за одну загрузку. */
        const val MAX_REPAIRS = 2
        /** Лимит починок исчерпан: только редкая проверка. */
        const val GIVE_UP_MS = 60 * 60_000L

        /** Зависшие команды сняты, больше ничего не делали. `n=0` — ответили сами, снимать было нечего. */
        fun reaped(o: Outcome): Boolean = o.kind == Kind.REAPED && field(o.line, "n") != "0"

        fun stuckOrReaped(o: Outcome): Boolean = o.kind == Kind.STUCK || o.kind == Kind.REAPED

        /**
         * Чем действовать после [record] = true. Рано чинить (его автозапуск, открытый экран) — [Mode.WATCH]: `ensure` остановил бы
         * приложение, если автозапуск кончился или экран закрыли между двумя запусками скрипта, — мимо лимита починок.
         */
        fun mode(checked: Outcome): Mode = when {
            checked.kind == Kind.STUCK -> Mode.REAP
            field(checked.line, "booting") == "1" || inFront(checked) && stopsApp(checked.line) -> Mode.WATCH
            else -> Mode.ENSURE
        }

        /** Ответ `ensure`, после которого приложение остановлено нами или могло быть остановлено (ответа нет). */
        private fun stopped(o: Outcome): Boolean = when (o.kind) {
            Kind.OK -> true
            Kind.FAIL -> PERMANENT.none { o.line.startsWith("$FAIL $it") }
            // Без признаков — это уже следующая проверка, а не ответ `ensure`.
            Kind.DRIFT -> !isWaiting(o) && listOf("deferred", "booting").none { field(o.line, it) == "1" }
            Kind.SKIP, Kind.STUCK, Kind.REAPED -> false
        }

        /** Ускоритель занят: операция по кнопке или его команда ещё идёт. */
        private fun isWaiting(o: Outcome): Boolean = o.kind == Kind.DRIFT && field(o.line, "op") == "1"

        /** Экран ускорителя впереди: человек ждёт ответа кнопки. */
        fun inFront(o: Outcome): Boolean = field(o.line, "front") == "1"

        /** Его команда только что запущена: ответит или зависнет, станет ясно к следующей проверке. */
        fun pending(o: Outcome): Boolean = field(o.line, "pending") == "1"

        /**
         * Смотреть ли снова через [STUCK_MS], не дожидаясь шага хранителя. [last] — ответ reap или ensure, а если
         * их не запускали — та же проверка [checked].
         */
        fun again(checked: Outcome, last: Outcome): Boolean =
            last.kind != Kind.FAIL && (reaped(last) || inFront(checked) || pending(checked) || frontDeferred(last))

        /** Экран открыли, пока запускался `ensure`. */
        private fun frontDeferred(o: Outcome): Boolean = field(o.line, "deferred") == "1" && field(o.line, "focus") != "0"

        /** Строка без признаков, которые меняются сами по себе: открыт ли экран, идёт ли команда. */
        fun state(o: Outcome): String = o.line.replace(MOMENT, "")
        private val MOMENT = Regex(" (?:front|pending)=1(?=\\s|$)")
        /** Приписка `ensure` к той же находке. */
        private val DEFERRED = Regex(" deferred=1(?: focus=0)?$")

        /** Для починки приложение придётся остановить (active ≠ boot). */
        private fun stopsApp(line: String): Boolean = field(line, "active") != field(line, "boot")

        const val TOAST_TEXT = "Ускоритель карт: его команда зависла, EvoDeck её снял. Подождите минуту; " +
            "если написано «не включено» или «не завершена» — нажмите кнопку ещё раз. Дальше об этом — только в журнале."
        private const val REAPED_WHY = "это команды самого ускорителя, а не EvoDeck: система не ответила на них, и его кнопки молчали бы " +
            "до 2 минут. Приложение не тронуто; каждая снятая команда — в logs/speedup-keep.log"
        private val KINDS = Regex("\\scmd=([a-z,-]+)")

        /** Пояснение к строке скрипта для журнала; null — строка понятна сама или о ней сообщают отдельно. */
        fun explain(o: Outcome): String? {
            val l = state(o)
            return when {
                l.startsWith("SPEEDUP_SKIP user off") ->
                    "ускоритель выключен его кнопкой «Выключить» до перезагрузки; EvoDeck не вмешивается, включить — «Включить» в нём"
                l.startsWith("SPEEDUP_SKIP status off") -> "ускорение выключено в ускорителе; EvoDeck не вмешивается"
                field(l, "op") == "1" -> "ускоритель выполняет операцию — ждём, не мешаем"
                field(l, "booting") == "1" -> "ускоритель ещё запускается сам (до 6 минут после загрузки), кнопки могут не отвечать"
                field(l, "focus") == "0" -> "система не ответила, открыт ли экран ускорителя: починку отложили, приложение не тронуто"
                o.kind == Kind.DRIFT && (inFront(o) || field(l, "deferred") == "1") ->
                    "запуск ускорителя не доделан, но его экран открыт: EvoDeck доделает, когда вы его закроете"
                l.endsWith(" inject=denied") ->
                    "проблема ускорителя, не EvoDeck: Android (SELinux) запретил Навигатору загрузить его библиотеку, последняя попытка " +
                        "ускорить карты не удалась. Службы ускорителя работают; исправить может только автор ускорителя"
                l.endsWith(" inject=failed") ->
                    "проблема ускорителя, не EvoDeck: его библиотека не загрузилась в Навигатор, последняя попытка ускорить карты не удалась. " +
                        "Подробности — в журнале самого ускорителя"
                o.kind == Kind.OK -> "запуск ускорителя доделан"
                l.startsWith("$FAIL stop") -> "ускоритель не удалось остановить для починки, настройки не тронуты"
                l.startsWith("$FAIL nowatch") -> "файлы ускорителя ещё не установлены: откройте его и нажмите «Включить»"
                l.startsWith("$FAIL services") -> "служба ускорителя не запустилась: откройте его вручную"
                o.kind == Kind.DRIFT -> "запуск ускорителя не доделан: если за минуту не справится сам, доделает EvoDeck (до двух раз за загрузку)"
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
         * Нет такой строки (ADB не поднят, скрипт не дошёл до конца, строка оборвана) — тоже ошибка.
         */
        fun parse(text: String): Outcome {
            val line = text.lines().mapNotNull { l -> RESULT.find(l)?.let { l.substring(it.range.first).trim() } }.lastOrNull()
                ?: return Outcome(Kind.FAIL, "$FAIL run: ${text.trim().take(120)}")
            return Outcome(Kind.valueOf(line.substringBefore(' ').removePrefix("SPEEDUP_")), line)
        }

        /** Строка с полями без них — оборванная: `boot=` и `n=` скрипт пишет всегда. */
        private val RESULT = Regex("(?<![\\w/])SPEEDUP_(?:(?:OK|DRIFT) boot=\\d|(?:STUCK|REAPED) n=\\d|(?:SKIP|FAIL) \\S)")
    }
}
