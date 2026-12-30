package com.evolute.evodeck.core

/**
 * Общий межпроцессный реестр SELinux-hold (docs/SELINUX-HOLD.md). Тот же протокол реализуют
 * `evo-common.sh` (evo_se_open / evo_enforce_restore) и `native/src/EvoSelinuxHold.java`
 * (EvoInstall, EvoHvacDaemon). Здесь — чистая логика (JVM-тесты) и shell-команды для [SelinuxWindow].
 *
 * Владелец permissive — каталог `/dev/evodeck-hold/evo-inject-*.lock` (tmpfs, ребут стирает) с `pid`
 * и `meta` («uptime взятия» и starttime процесса: возраст не зависит от настенных часов, а
 * переиспользованный pid не сойдёт за владельца). Каталог 0755 root: чужой процесс hold не подложит.
 * Маркеры: `owed` — владелец сам снял Enforcing; `done` — permissive ему больше не нужен.
 * `evo-enforce-deferred` — долг «вернуть Enforcing», гасит последний живой владелец; стирается
 * только после подтверждённого Enforcing.
 */
object SelinuxHoldPolicy {
    const val DIR = "/dev/evodeck-hold"
    const val DEFERRED = "$DIR/evo-enforce-deferred"
    /** Долги прошлых версий: до 1.103 реестр лежал в общедоступном /dev/evodeck. */
    const val DEFERRED_OLD = "/dev/evodeck/evo-enforce-deferred"
    const val OWED_OLD = "/dev/evodeck/evo-enforce-owed"
    /** pid-файл EvoInstall до 1.102 (и пишется до сих пор — для старого SelinuxWindow). */
    const val LEGACY_HOLD = "/data/local/tmp/evodeck/run/selinux-install.hold"
    const val LEGACY_DEFERRED = "/data/local/tmp/evodeck/run/selinux-install.deferred"
    const val LEGACY_NAME = "selinux-install.hold"

    /** Hold старше — протух, даже если pid жив (pid переиспользован, владелец завис). */
    const val MAX_AGE_S = 300L

    /** Каталог без pid (mkdir уже сделан, pid ещё пишется) считаем живым не дольше. */
    const val NO_PID_GRACE_S = 10L

    const val HOLD_MARK = "EVO_SELINUX_HOLD"

    private val SAFE_NAME = Regex("[A-Za-z0-9._-]+")

    data class Hold(
        val name: String,
        val pid: Int?,
        /** Процесс есть и его starttime совпал с записанным в `meta` (если оба прочитаны). */
        val pidAlive: Boolean,
        /** Возраст по `/proc/uptime`, с (у pid-файла старого EvoInstall — по mtime); -1 — не прочитан. */
        val ageS: Long,
        val owed: Boolean
    )

    enum class Action { NOTHING, DEFER, RESTORE }

    data class Verdict(
        val action: Action,
        /** Живые чужие hold (для журнала). */
        val live: List<String>,
        /** Протухшие: снять у них `owed`; окна `evo-inject-se-*` удалить. */
        val stale: List<String>,
        /** Жив hold старого EvoInstall: долг продублировать в его deferred. */
        val legacyLive: Boolean
    )

    fun isLive(h: Hold): Boolean = when {
        h.pid == null -> h.ageS in 0..NO_PID_GRACE_S
        !h.pidAlive -> false
        h.ageS > MAX_AGE_S -> false
        else -> true
    }

    /**
     * Решение при снятии своего hold. [selfOwed] — мы сняли Enforcing; [deferred] — есть долг;
     * [force] — вернуть Permissive, оставшийся без владельцев (процесс погиб посреди окна).
     */
    fun decide(selfOwed: Boolean, deferred: Boolean, holds: List<Hold>, force: Boolean = false): Verdict {
        val live = holds.filter(::isLive)
        val stale = holds.filterNot(::isLive)
        val owe = selfOwed || deferred || force || stale.any { it.owed }
        val action = when {
            !owe -> Action.NOTHING
            live.isNotEmpty() -> Action.DEFER
            else -> Action.RESTORE
        }
        return Verdict(
            action,
            live.map { it.name },
            stale.map { it.name }.filter { it != LEGACY_NAME && SAFE_NAME.matches(it) },
            live.any { it.name == LEGACY_NAME }
        )
    }

    fun lockName(tag: String, pid: Int): String = "evo-inject-se-$tag-$pid.lock"

    fun lockPath(tag: String, pid: Int): String = "$DIR/${lockName(tag, pid)}"

    /** starttime процесса `$p` (поле 22 stat; считаем после последней «) » — в имени бывают пробелы). */
    private const val START_OF_P = "\$(sed 's/.*) //' /proc/\$p/stat 2>/dev/null | cut -d ' ' -f 20)"
    private const val UPTIME = "\$(cut -d . -f 1 /proc/uptime 2>/dev/null)"

    /**
     * Взять hold БЕЗ owed и напечатать EVO_HOLD_OK (при успехе) и режим последней строкой. Режим
     * читается уже под hold: чужой владелец, закрываясь, увидит нас и не вернёт Enforcing посреди окна.
     */
    fun acquireCmd(tag: String, pid: Int): String {
        val l = lockPath(tag, pid)
        return "mkdir -p $DIR 2>/dev/null; chmod 755 $DIR 2>/dev/null; rm -rf $l 2>/dev/null; p=$pid; " +
            "mkdir $l 2>/dev/null && echo \"$UPTIME $START_OF_P\" > $l/meta && echo $pid > $l/pid " +
            "&& echo EVO_HOLD_OK; getenforce"
    }

    /** Пометить свой hold: Enforcing снимаем мы (вызывается ДО setenforce 0). */
    fun oweCmd(tag: String, pid: Int): String = ": > ${lockPath(tag, pid)}/owed"

    /** Сканер чужих hold: строки `EVO_HOLD <name> <pid|-> <alive 0/1> <age|-1> <owed 0/1>`. */
    private const val SCAN =
        "for L in $DIR/evo-inject-*.lock $LEGACY_HOLD; do u=; s=; " +
            "if [ -d \"\$L\" ]; then [ -f \"\$L/done\" ] && continue; F=\$L/pid; " +
            // mkdir уже сделан, pid пишется: ждём чуть-чуть, а не верим часам.
            "[ -s \"\$F\" ] || sleep 0.5 2>/dev/null || sleep 1; { read -r u s < \"\$L/meta\"; } 2>/dev/null; " +
            // run/ открыт на запись всем: pid-файл не от root не признаём.
            "else [ -f \"\$L\" ] || continue; [ \"\$(stat -c %u \"\$L\" 2>/dev/null || echo 0)\" = 0 ] || continue; F=\$L; fi; " +
            "p=\$(cat \"\$F\" 2>/dev/null); " +
            "v=0; case \"\$p\" in ''|*[!0-9]*) p=- ;; *) [ -d /proc/\$p ] && v=1 ;; esac; " +
            // Другой starttime — тот же pid у чужого процесса.
            "if [ \$v = 1 ]; then c=$START_OF_P; case \"\$s\" in ''|*[!0-9]*) ;; *) " +
            "case \"\$c\" in ''|*[!0-9]*) ;; *) [ \"\$c\" = \"\$s\" ] || v=0 ;; esac ;; esac; fi; " +
            // Возраст: по uptime из meta; mtime — только у старого pid-файла и каталога без pid.
            "N=; m=; if [ -n \"\$u\" ]; then N=$UPTIME; m=\$u; " +
            "elif [ ! -d \"\$L\" ] || [ \"\$p\" = - ]; then N=\$(date +%s 2>/dev/null); m=\$(stat -c %Y \"\$L\" 2>/dev/null); fi; " +
            "a=-1; case \"\$N\" in ''|*[!0-9]*) ;; *) case \"\$m\" in ''|*[!0-9]*) ;; *) a=\$((N-m)) ;; esac ;; esac; " +
            "o=0; [ -f \"\$L/owed\" ] && o=1; " +
            "echo \"EVO_HOLD \${L##*/} \$p \$v \$a \$o\"; done; " +
            "for D in $DEFERRED $DEFERRED_OLD $OWED_OLD $LEGACY_DEFERRED; do [ -f \$D ] && echo EVO_DEFERRED; done; " +
            "echo EVO_ENF=\$(getenforce 2>/dev/null)"

    /**
     * Шаг 1 снятия: при [owed] долг пишем ДО снятия своего hold (закрывает гонку двух
     * последних владельцев), снимаем свой каталог, печатаем чужие hold.
     */
    fun releaseScanCmd(ownLock: String?, owed: Boolean): String = buildString {
        if (owed) append(": > $DEFERRED 2>/dev/null; ")
        if (ownLock != null) append("rm -rf $ownLock 2>/dev/null; ")
        append(SCAN)
    }

    data class Scan(val holds: List<Hold>, val deferred: Boolean, val enforce: Boolean?)

    fun parseScan(out: String?): Scan {
        val holds = mutableListOf<Hold>()
        var deferred = false
        var enf: Boolean? = null
        for (raw in out.orEmpty().lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("EVO_HOLD ") -> {
                    val f = line.split(Regex("\\s+"))
                    if (f.size < 6) continue
                    holds += Hold(
                        name = f[1],
                        pid = f[2].toIntOrNull(),
                        pidAlive = f[3] == "1",
                        ageS = f[4].toLongOrNull() ?: -1L,
                        owed = f[5] == "1"
                    )
                }
                line == "EVO_DEFERRED" -> deferred = true
                line.startsWith("EVO_ENF=") -> enf = SelinuxWindowPolicy.parseEnforce(line.removePrefix("EVO_ENF="))
            }
        }
        return Scan(holds, deferred, enf)
    }

    private fun staleCleanup(stale: List<String>): String = stale.joinToString("") { n ->
        if (n.startsWith("evo-inject-se-")) "rm -rf $DIR/$n 2>/dev/null; " else "rm -f $DIR/$n/owed 2>/dev/null; "
    }

    /**
     * Шаг 2 при RESTORE: вернуть Enforcing и только ПОСЛЕ подтверждения стереть долги (сбой
     * setenforce или обрыв посреди команды оставляет долг следующему владельцу). Последняя
     * строка — фактический режим.
     */
    fun restoreCmd(v: Verdict): String =
        ": > $DEFERRED 2>/dev/null; " + staleCleanup(v.stale) +
            "setenforce 1 2>&1 || su 0 setenforce 1 2>&1 || su -c 'setenforce 1' 2>&1; " +
            "E=\$(getenforce 2>/dev/null); " +
            "[ \"\$E\" = Enforcing ] && rm -f $DEFERRED $DEFERRED_OLD $OWED_OLD $LEGACY_DEFERRED 2>/dev/null; " +
            "echo \"\$E\""

    /** Шаг 2 при DEFER: долг остаётся живому владельцу; печатает [HOLD_MARK]. */
    fun deferCmd(v: Verdict): String =
        staleCleanup(v.stale) +
            ": > $DEFERRED 2>/dev/null; " +
            (if (v.legacyLive) ": > $LEGACY_DEFERRED 2>/dev/null; " else "") +
            "echo $HOLD_MARK; getenforce"
}
