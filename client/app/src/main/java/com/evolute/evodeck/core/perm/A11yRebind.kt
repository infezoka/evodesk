package com.evolute.evodeck.core.perm

/**
 * Перепривязка одной службы доступности EvoDeck (docs/SELF-GRANT.md «Служба доступности после обновления»).
 *
 * После обновления APK или падения процесса служба остаётся в `enabled_accessibility_services`, но система её не держит: она в «Crashed
 * services» либо подключена и не видит ни одного окна. Система перечитывает службу, только когда запись пропала из списка и появилась
 * снова. Переключаем одну нашу запись, чужие не трогаем. Без Android SDK — покрыто тестами.
 */
internal object A11yRebind {

    const val KEY = "enabled_accessibility_services"
    private const val ENABLED_KEY = "accessibility_enabled"

    /** Система узнаёт о списке через ContentObserver: запись вернулась раньше — выключения она не заметит. */
    const val OFF_MS = 1_500L
    private const val RETRY_MS = 1_000L

    /** Что о службе говорит система (`dumpsys accessibility`). */
    enum class Sys(val text: String) {
        BOUND("привязана"),
        BINDING("привязывается"),
        CRASHED("в списке упавших"),
        NOT_BOUND("включена, но не привязана"),
        NOT_ENABLED("не включена"),
        UNKNOWN("состояние не прочитано")
    }

    /** Что служба видит сама, из своего процесса. */
    enum class Local(val text: String) {
        OK("работает"),
        /** Подключена, но список окон пуст, хотя экран горит: SystemUI виден здоровой службе всегда (журнал 28.12.2026, 20:02). */
        BLIND("подключена, но не видит окон"),
        OFF("не подключена")
    }

    enum class Action { NONE, WAIT, REBIND, RESTORE, HINT }

    /** Столько проверок подряд ждём систему, прежде чем переключать. */
    const val WAIT_BINDING = 3
    const val WAIT_BOUND = 1

    /** [pending] — прошлое переключение оборвалось после «выкл»: запись убрали мы, а не пользователь. */
    fun decide(local: Local, sys: Sys, pending: Boolean, waits: Int): Action = when {
        local == Local.OK -> Action.NONE
        sys == Sys.NOT_ENABLED -> if (pending) Action.RESTORE else Action.HINT
        sys == Sys.BINDING && waits < WAIT_BINDING -> Action.WAIT
        sys == Sys.BOUND && local == Local.OFF && waits < WAIT_BOUND -> Action.WAIT
        else -> Action.REBIND
    }

    /**
     * Не чаще раза в [MIN_MS] и не больше [MAX] раз за загрузку на одну версию APK. [key] меняется с перезагрузкой и обновлением —
     * тогда счёт с нуля. [at] — монотонные часы: внутри одной загрузки их сравнивать можно.
     */
    data class History(val key: String, val count: Int, val at: Long) {
        fun allowed(nowKey: String, now: Long): Boolean = key != nowKey || count < MAX && now - at >= MIN_MS

        fun next(nowKey: String, now: Long) = History(nowKey, if (key == nowKey) count + 1 else 1, now)

        companion object {
            const val MIN_MS = 10 * 60_000L
            const val MAX = 4
        }
    }

    private val COMPONENT = Regex("""([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)""")
    private val SECTIONS = listOf("Bound services:{", "Enabled services:{", "Binding services:{", "Crashed services:{")

    /**
     * Разбор `dumpsys accessibility` (Android 11). Включённые, привязываемые и упавшие службы перечислены компонентами, а привязанные —
     * только подписью (`Service[label=EvoDeck, …`), поэтому нужна [label].
     */
    fun parse(dump: String, pkg: String, cls: String, label: String, user: Int): Sys {
        val from = dump.indexOf("attributes:{id=$user,").takeIf { it >= 0 } ?: return Sys.UNKNOWN
        val state = dump.substring(from).substringBefore("User state[")
        fun section(head: String): String? {
            val s = state.indexOf(head).takeIf { it >= 0 } ?: return null
            val body = s + head.length
            val end = SECTIONS.mapNotNull { h -> state.indexOf(h, body).takeIf { it >= 0 } }.minOrNull() ?: state.length
            return state.substring(body, end)
        }
        fun String.hasUs() = COMPONENT.findAll(this).any { m ->
            m.groupValues[1] == pkg && m.groupValues[2].let { if (it.startsWith(".")) pkg + it else it } == cls
        }
        val enabled = section(SECTIONS[1]) ?: return Sys.UNKNOWN
        val bound = section(SECTIONS[0]) ?: return Sys.UNKNOWN
        return when {
            !enabled.hasUs() -> Sys.NOT_ENABLED
            section(SECTIONS[3])?.hasUs() == true -> Sys.CRASHED
            section(SECTIONS[2])?.hasUs() == true -> Sys.BINDING
            bound.hasUs() || label.isNotBlank() && "label=$label," in bound -> Sys.BOUND
            else -> Sys.NOT_BOUND
        }
    }

    /**
     * Живое значение списка; null — не прочитано. Файл `settings_secure.xml` здесь не годится: система дописывает его с задержкой, и после
     * «выкл» в нём ещё стояла бы наша запись.
     */
    private fun live(run: (String) -> Pair<Int, String>): String? {
        val (rc, out) = run("settings get secure $KEY")
        if (rc != 0) return null
        val v = out.trim().let { if (it == "null") "" else it }
        return v.takeIf { SelfGrantPlan.entries(it).all(COMPONENT::matches) }
    }

    /** Пустой список — удалить ключ: `put` с пустым значением разные сборки понимают по-разному. */
    private fun write(value: String, run: (String) -> Pair<Int, String>): Pair<Int, String> =
        run(if (value.isEmpty()) "settings delete secure $KEY" else "settings put secure $KEY '$value'")

    /**
     * Убрать нашу запись и вернуть. [mark] true — до первой записи, false — когда запись снова в списке: по этой метке следующий запуск
     * отличит обрыв посередине от выключения пользователем.
     */
    fun rebind(
        pkg: String, cls: String, pause: (Long) -> Unit, mark: (Boolean) -> Unit, run: (String) -> Pair<Int, String>
    ): SelfGrant.Step {
        val before = live(run) ?: return step(cls, SelfGrant.Outcome.UNCONFIRMED, "список служб не прочитан — не меняем")
        // Нашей записи нет — выключили её не мы: включать обратно решает не этот путь.
        if (!SelfGrantPlan.containsComponent(before, pkg, cls)) return step(cls, SelfGrant.Outcome.SKIPPED, "службы нет в списке включённых")
        mark(true)
        write(SelfGrantPlan.removeComponent(before, pkg, cls), run)
        pause(OFF_MS)
        return restore(pkg, cls, before, pause, mark, run)
    }

    /** Вернуть нашу запись. [fallback] — список до переключения, если живой не читается; null — тогда не пишем. */
    fun restore(
        pkg: String, cls: String, fallback: String?, pause: (Long) -> Unit, mark: (Boolean) -> Unit, run: (String) -> Pair<Int, String>
    ): SelfGrant.Step {
        var why = ""
        repeat(3) { attempt ->
            if (attempt > 0) pause(RETRY_MS)
            // Список за это время мог поменять кто-то ещё — дописываемся к нынешнему. Не прочитан — возвращаем прежний целиком: иначе
            // служба осталась бы выключенной нами.
            val now = live(run)
            val value = if (now != null) SelfGrantPlan.mergeComponent(now, pkg, cls)
                else fallback ?: return step(cls, SelfGrant.Outcome.UNCONFIRMED, "список служб не прочитан — не меняем")
            value?.let { merged ->
                val r = write(merged, run)
                if (r.first != 0) why = SelfGrantPlan.firstLine(r.second)
            }
            // `settings put` на F515 может примениться и зависнуть на выходе: верим списку, а не коду возврата.
            if (SelfGrantPlan.containsComponent(live(run), pkg, cls)) {
                if (run("settings get secure $ENABLED_KEY").let { it.first == 0 && it.second.trim() != "1" }) {
                    run("settings put secure $ENABLED_KEY 1")
                }
                mark(false)
                return step(cls, SelfGrant.Outcome.GRANTED, "")
            }
        }
        return step(cls, SelfGrant.Outcome.FAILED, why.ifEmpty { "служба не вернулась в список" })
    }

    private fun step(cls: String, o: SelfGrant.Outcome, detail: String) = SelfGrant.Step("a11y:${cls.substringAfterLast('.')}", o, detail)
}
