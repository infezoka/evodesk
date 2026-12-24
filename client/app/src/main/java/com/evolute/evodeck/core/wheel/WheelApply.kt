package com.evolute.evodeck.core.wheel

/**
 * Включение/выключение помощника EvoKeys с проверкой и откатом (вызывает CapabilityExecutor).
 *
 * 23.12.2026: `on` на загрузке молчал дольше таймаута сокета (8 с), клиент принял это за сбой и откатил
 * РАБОТАВШЕГО помощника в off. Поэтому ошибка вызова сама по себе — не повод для отката: сначала
 * спрашиваем машину. Гасим только когда помощника точно нет; если состояние не прочитать — не трогаем,
 * через минуту его проверит [WheelAgentSync.guard]. Чистая логика, проверяется на JVM.
 */
internal object WheelApply {

    enum class State { ALIVE, DEAD, BUSY, UNKNOWN }

    data class Probe(val state: State, val pid: String = "")

    class Failure(message: String) : IllegalStateException(message)

    private const val POLL_MS = 2_000L
    /** Скрипт ещё работает: сам он ждёт помощника до ~25 с. */
    private const val BUSY_POLLS = 15
    /** Машина не отвечает: столько же ждать незачем. */
    private const val UNKNOWN_POLLS = 3

    /**
     * Живой помощник ищется по процессу, а не только по agent.pid: маркер мог не записаться (EACCES).
     * Строка с `CLASSPATH=` — это sh, который его запускает, либо сама эта проверка.
     */
    const val PROBE_CMD: String =
        "K=\${EVO_KEYS_DIR:-/data/local/tmp/evodeck-keys}; p=; " +
            "for q in \$(cat \$K/agent.pid 2>/dev/null) \$(pgrep -f '[E]voKeys run' 2>/dev/null); do " +
            "l=\$( { tr '\\000' ' ' < /proc/\$q/cmdline; } 2>/dev/null ); " +
            "case \"\$l\" in *CLASSPATH=*) ;; *'EvoKeys run'*) p=\$q; break ;; esac; done; " +
            "echo \"wheel pid=\$p enabled=\$(cat \$K/enabled 2>/dev/null) " +
            "busy=\$(pgrep -f '[e]vo-keys-apply.sh' 2>/dev/null | wc -l) end\""

    private val PROBE_RX = Regex("wheel pid=(\\d*) enabled=(\\S*) busy=\\s*(\\d+) end")

    fun parse(out: String): Probe {
        val m = PROBE_RX.find(out) ?: return Probe(State.UNKNOWN)
        val (pid, enabled, busy) = m.destructured
        return when {
            pid.isNotEmpty() && enabled == "on" -> Probe(State.ALIVE, pid)
            busy != "0" -> Probe(State.BUSY, pid)
            else -> Probe(State.DEAD, pid)
        }
    }

    /**
     * @param source кто просит (ui, api, wheel-screen…): попадает в журнал и в agent.log (`from=`)
     * @param run запуск скрипта: включить/выключить, метка источника -> строка APPLY_*
     */
    fun execute(
        on: Boolean,
        source: String,
        run: (Boolean, String) -> String,
        probe: () -> Probe,
        pause: (Long) -> Unit,
        log: (String) -> Unit
    ): String {
        val what = if (on) "on" else "off"
        log("apply $what: источник $source")
        var error: String? = null
        val out = try {
            run(on, source)
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
            ""
        }
        if (!on) {
            if (error == null) return out
            log("apply off ($source): ошибка — ${error.take(160)}")
            throw Failure(error)
        }

        val st = settle(probe, pause)
        val why = error ?: "скрипт ответил «${out.take(80)}»"
        return when (st.state) {
            State.ALIVE -> {
                if (error != null) log("apply on ($source): ${error.take(160)}; помощник жив pid=${st.pid} — отката нет")
                out.ifBlank { "APPLY_OK evo-keys on pid=${st.pid} (подтверждено проверкой)" }
            }
            State.DEAD -> {
                log("rollback off ($source): помощник не запущен, причина — ${why.take(160)}")
                val rb = runCatching { run(false, "rollback-$source") }
                    .getOrElse { "ошибка: ${it.message ?: it.javaClass.simpleName}" }
                log("rollback off ($source): ${rb.take(120)}")
                throw Failure("помощник EvoKeys не запущен: $why; откат: ${rb.take(120)}")
            }
            State.BUSY, State.UNKNOWN -> {
                log("apply on ($source): состояние не подтверждено (${why.take(160)}) — отката нет, проверит guard")
                out.ifBlank { "не подтверждено (${why.take(80)}); проверю в фоне" }
            }
        }
    }

    /** Дождаться определённого ответа: скрипт после обрыва связи продолжает работать на машине. */
    private fun settle(probe: () -> Probe, pause: (Long) -> Unit): Probe {
        var unknown = 0
        var st = Probe(State.UNKNOWN)
        for (i in 0 until BUSY_POLLS) {
            st = runCatching(probe).getOrDefault(Probe(State.UNKNOWN))
            if (st.state == State.ALIVE || st.state == State.DEAD) return st
            if (st.state == State.UNKNOWN && ++unknown >= UNKNOWN_POLLS) return st
            pause(POLL_MS)
        }
        return st
    }
}
