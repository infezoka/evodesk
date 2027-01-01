package com.evolute.evodeck.core

/**
 * Решение «просить ли adbd перезапуститься от root» (`root:` в протоколе ADB, то же,
 * что `adb root` / `Dadb.root()`). Без Android-классов — покрыто unit-тестами.
 *
 * Зачем: после ребута/удаления сторонних утилит adbd может подняться от shell (uid 2000).
 * Тогда EvoCar/EvoHvacDaemon/EvoInstall не работают. На debuggable-прошивке adbd по
 * запросу `root:` перезапускается от root; на production-сборке отвечает
 * «adbd cannot run as root in production builds» — тогда остаёмся на shell.
 *
 * Состояние общее на процесс: попытка перезапуска рвёт все текущие сессии adbd
 * (поток EvoCar, serve FogBrake), поэтому не чаще [COOLDOWN_MS] и не больше
 * [MAX_ATTEMPTS] раз за процесс. После подтверждённого root `id -u` больше не спрашиваем
 * до [ROOT_RECHECK_MS].
 */
object AdbRootPolicy {

    /** Ответ adbd на `root:` (первая строка). */
    enum class Reply { RESTARTING, ALREADY, REFUSED }

    /** Пауза между неудачными попытками: каждая рвёт все сессии adbd. */
    const val COOLDOWN_MS = 5 * 60_000L

    /** Не больше попыток за жизнь процесса. */
    const val MAX_ATTEMPTS = 3

    /** Подтверждённый root перепроверяем не чаще (adbd мог перезапуститься от shell). */
    const val ROOT_RECHECK_MS = 10 * 60_000L

    /** Сколько ждать перезапуска adbd после «restarting adbd as root». */
    const val RESTART_WAIT_MS = 6_000L

    /** Пауза перед первым переподключением: adbd завершается не мгновенно. */
    const val RESTART_SETTLE_MS = 1_000L

    /** Пауза между переподключениями при ожидании нового adbd. */
    const val RECONNECT_PAUSE_MS = 500L

    /** Повтор одной и той же диагностической строки журнала не чаще. */
    const val LOG_REPEAT_MS = 60_000L

    /** «Всё хорошо» — реже: раз в минуту эти строки забивали журнал и читались как сбой ADB. */
    const val LOG_OK_REPEAT_MS = 30 * 60_000L
    val OK_KEYS = setOf("root-cached", "uid-root", "probe-raw", "root-hint")

    fun parseReply(line: String?): Reply {
        val s = line.orEmpty().trim().lowercase()
        return when {
            s.startsWith("restarting") -> Reply.RESTARTING
            s.contains("already") -> Reply.ALREADY
            else -> Reply.REFUSED
        }
    }

    /** `id -u` → uid; мусор/пусто → null. */
    fun parseUid(out: String?): Int? =
        out.orEmpty().trim().lineSequence().firstOrNull()?.trim()?.toIntOrNull()

    /**
     * Одна команда диагностики свойств adbd до запроса `root:` (вывод — `key=value` через
     * пробел, см. [parseProps]). Значения без пробелов: это числа/флаги.
     */
    const val PROPS_CMD =
        "echo \"dbg=\$(getprop ro.debuggable) secure=\$(getprop ro.secure) " +
            "root=\$(getprop service.adb.root) tcp=\$(getprop service.adb.tcp.port) " +
            "ptcp=\$(getprop persist.adb.tcp.port)\""

    /**
     * `key=value` из всех строк вывода (одна строка [PROPS_CMD] или построчный [PROBE_CMD]).
     * NUL/управляющие символы (хвост `attr/current`) вырезаются; токены без `=` (сообщения
     * shell вида «getenforce: not found») пропускаются. Повтор ключа — побеждает первый.
     */
    fun parseProps(out: String?): Map<String, String> {
        val res = LinkedHashMap<String, String>()
        sanitize(out).split(Regex("\\s+")).forEach { kv ->
            val i = kv.indexOf('=')
            if (i > 0) {
                val k = kv.substring(0, i)
                if (k.all { it.isLetterOrDigit() } && k !in res) res[k] = kv.substring(i + 1).trim()
            }
        }
        return res
    }

    /** Первая непустая строка после [sanitize]. */
    fun firstLine(out: String?): String =
        sanitize(out).lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()

    /** NUL и прочие управляющие символы (кроме пробелов/переводов строк) — вон. */
    fun sanitize(out: String?): String =
        out.orEmpty().filter { it == '\n' || it == '\r' || it == '\t' || it >= ' ' }.trim()

    /**
     * Порт TCP задан (service.* или persist.*): после перезапуска adbd снова слушает 5555.
     * Иначе root-перезапуск может оставить adbd только на USB — потеряем ADB до ребута.
     */
    fun tcpPortConfigured(props: Map<String, String>): Boolean =
        listOf("tcp", "ptcp").any { k -> props[k].orEmpty().let { it.isNotEmpty() && it != "0" } }

    /** Нужна ли проверка/запись TCP-порта перед root-перезапуском: пустой probe — тоже «не задан». */
    fun portCheckRequired(props: Map<String, String>): Boolean = !tcpPortConfigured(props)

    /**
     * Одна команда до любых решений: uid и SELinux-контекст shell-процесса adbd, режим
     * SELinux, наличие `su` и свойства adbd. Каждый ключ — отдельным `echo`, без кавычек и
     * без `tr`: в 1.64 одна строка с `"…$(tr -d '\000' …)…"` дала в журнале только `uid=0`.
     * NUL из `attr/current` режет [sanitize] (а builtin echo и так обрывает строку на NUL).
     * `id -Z` и `/sys/fs/selinux/enforce` — запасные источники ctx/enf. Разбор — [parseProps].
     */
    const val PROBE_CMD =
        "echo uid=\$(id -u 2>/dev/null); " +
            "echo ctx=\$(cat /proc/self/attr/current 2>/dev/null); " +
            "echo idz=\$(id -Z 2>/dev/null); " +
            "echo enf=\$(getenforce 2>/dev/null); " +
            "echo sel=\$(cat /sys/fs/selinux/enforce 2>/dev/null); " +
            "echo su=\$(command -v su 2>/dev/null); " +
            "echo dbg=\$(getprop ro.debuggable); " +
            "echo secure=\$(getprop ro.secure); " +
            "echo root=\$(getprop service.adb.root); " +
            "echo tcp=\$(getprop service.adb.tcp.port); " +
            "echo ptcp=\$(getprop persist.adb.tcp.port)"

    /** uid из [PROBE_CMD]; null — `id` не ответил числом. */
    fun probeUid(props: Map<String, String>): Int? = props["uid"]?.toIntOrNull()

    /** Домен su (`u:r:su:s0`): adbd перезапущен по `root:` с root_seclabel. */
    fun suContext(ctx: String?): Boolean = ctx.orEmpty().contains(":su:")

    /** SELinux-контекст: `attr/current`, иначе `id -Z`; "" — не прочитан. */
    fun context(props: Map<String, String>): String =
        props["ctx"].orEmpty().ifEmpty { props["idz"].orEmpty() }.takeIf { it.startsWith("u:") }.orEmpty()

    /** true/false — режим известен; null — ни getenforce, ни /sys/fs/selinux/enforce. */
    fun enforcing(props: Map<String, String>): Boolean? {
        val enf = props["enf"].orEmpty()
        return when {
            enf.equals("Enforcing", ignoreCase = true) -> true
            enf.equals("Permissive", ignoreCase = true) || enf.equals("Disabled", ignoreCase = true) -> false
            props["sel"] == "1" -> true
            props["sel"] == "0" -> false
            else -> null
        }
    }

    /** Короткая сводка для журнала: всегда все ключи, пустые — «?». */
    fun summary(props: Map<String, String>): String {
        fun v(s: String?) = s.orEmpty().ifEmpty { "?" }
        val enf = when (enforcing(props)) {
            true -> "Enforcing"
            false -> props["enf"].orEmpty().ifEmpty { "Permissive" }
            null -> "?"
        }
        return "uid=${v(props["uid"])} ctx=${v(context(props))} enf=$enf su=${v(props["su"])} " +
            "service.adb.root=${v(props["root"])} dbg=${v(props["dbg"])}"
    }

    /** Последний разобранный probe процесса (для подсказок [SelinuxWindow]). */
    @Volatile
    var lastProps: Map<String, String> = emptyMap()

    /**
     * Подсказка для журнала, когда adbd УЖЕ root: `root:` тут ничего не даст (adbd ответит
     * «already running as root» без перезапуска). null — замечаний нет.
     *
     * Проверено в 1.59: из домена su в Enforcing binder-вызовы к system_server режутся
     * (`avc denied call system_server -> su` → DeadObjectException). Так же
     * режется передача `ICarProperty` из car_service в su (avc transfer, docs/FOG-BRAKE.md):
     * поток EvoCar поэтому идёт из домена shell ([EvoCarLaunch]).
     */
    fun rootHint(props: Map<String, String>): String? {
        val ctx = context(props)
        val enforcing = enforcing(props)
        return when {
            ctx.isNotEmpty() && !suContext(ctx) && enforcing == true ->
                "uid=0, но контекст «$ctx» не su при Enforcing: binder к car_service/system_server " +
                    "может резаться SELinux (DeadObjectException), root: не поможет; " +
                    "поток EvoCar идёт из домена shell, климат и мост ПТФ откроют короткое окно setenforce 0"
            enforcing == true ->
                "uid=0 при Enforcing: binder из «${ctx.ifEmpty { "?" }}» к car_service/system_server " +
                    "может резаться SELinux (как avc su->system_server в 1.59); " +
                    "поток EvoCar идёт из домена shell, климат и мост ПТФ откроют короткое окно setenforce 0"
            enforcing == null && ctx.isEmpty() ->
                "uid=0, но ни SELinux-контекст, ни режим не прочитаны — причина DeadObject не ясна"
            enforcing == null ->
                "uid=0, контекст «$ctx», режим SELinux не прочитан"
            else -> null
        }
    }

    /**
     * Что делать, если `setenforce 0` не сработал (для журнала). Не действие: setprop
     * service.adb.root + перезапуск adbd из не-su контекста запрещён и рискует ADB.
     */
    fun setenforceHint(props: Map<String, String>): String {
        val ctx = context(props)
        val su = props["su"].orEmpty()
        return when {
            ctx.isEmpty() -> "контекст неизвестен; проверьте вручную `id -Z; getenforce; setenforce 0`"
            !suContext(ctx) && su.isEmpty() ->
                "контекст «$ctx» не su и su нет: setenforce запрещён политикой; нужен adbd в домене su " +
                    "(adb root на debuggable, service.adb.root=${props["root"].orEmpty().ifEmpty { "-" }}, " +
                    "dbg=${props["dbg"].orEmpty().ifEmpty { "?" }}) или правка sepolicy"
            !suContext(ctx) ->
                "контекст «$ctx» не su: setenforce запрещён; su=$su тоже не помог — нужен adbd в домене su или sepolicy"
            else -> "домен su, но setenforce отклонён: ядро/прошивка без права setenforce для su (neverallow?)"
        }
    }

    /** ro.debuggable=0: production adbd откажет в `root:` — пишем это в журнал явно. */
    fun productionBuild(props: Map<String, String>): Boolean = props["dbg"] == "0"

    /** Итог попытки забрать право на `root:`. */
    enum class Claim { OK, COOLDOWN, LIMIT }

    /** Состояние процесса; [Clock] подменяется в тестах. */
    class State(private val clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
        private var rootSeenAt: Long? = null
        private var lastAttemptAt: Long? = null
        private var attempts = 0

        /** Нужно ли вообще спрашивать `id -u` (root недавно подтверждён — нет). */
        @Synchronized
        fun needsCheck(): Boolean {
            val seen = rootSeenAt ?: return true
            return clock() - seen >= ROOT_RECHECK_MS
        }

        @Synchronized
        fun markRoot() {
            rootSeenAt = clock()
        }

        /**
         * Забрать право на попытку `root:`. false — лимит или cooldown: оставаться на shell.
         * Вызывать только когда `id -u` != 0.
         */
        @Synchronized
        fun claimAttempt(): Boolean = claim() == Claim.OK

        /** То же, что [claimAttempt], но с причиной отказа — для журнала. */
        @Synchronized
        fun claim(): Claim {
            rootSeenAt = null
            if (attempts >= MAX_ATTEMPTS) return Claim.LIMIT
            val last = lastAttemptAt
            val now = clock()
            if (last != null && now - last < COOLDOWN_MS) return Claim.COOLDOWN
            attempts++
            lastAttemptAt = now
            return Claim.OK
        }

        @Synchronized
        fun attempts(): Int = attempts

        /** Сколько осталось до конца cooldown (мс); 0 — не действует. */
        @Synchronized
        fun cooldownLeftMs(): Long {
            val last = lastAttemptAt ?: return 0
            return (COOLDOWN_MS - (clock() - last)).coerceAtLeast(0)
        }

        private val loggedAt = HashMap<String, Long>()

        /**
         * Анти-спам журнала: true — строку с ключом [key] писать (первый раз или прошло
         * [LOG_REPEAT_MS]). ensureRoot зовётся на каждую сессию EvoCar/климата.
         */
        @Synchronized
        fun shouldLog(key: String, repeatMs: Long = LOG_REPEAT_MS): Boolean {
            val now = clock()
            val prev = loggedAt[key]
            if (prev != null && now - prev < repeatMs) return false
            loggedAt[key] = now
            return true
        }

        /** После сбоя следующая строка «adbd от root» нужна сразу. */
        @Synchronized
        fun forgetOkLogs() {
            loggedAt.keys.removeAll(OK_KEYS)
        }
    }

    /** Общее состояние процесса (все экземпляры Adb/AdbShell). */
    val process = State()
}
