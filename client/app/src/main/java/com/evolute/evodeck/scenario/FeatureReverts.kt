package com.evolute.evodeck.scenario

/**
 * Отложенный возврат функций: «включить на время» ([Action.Feature.durationMs]) и «выключить,
 * когда…» ([Action.Feature.until]).
 *
 * Чистая логика без Android и таймеров: исполнитель сообщает о выполненных действиях
 * ([onExecuted]), рантайм раз в тик забирает наступившие возвраты ([takeDue]) и выполняет
 * их сам — движок не ждёт 10–20 минут и не блокируется.
 *
 * На одну функцию — не больше одного ожидающего возврата. Любая новая успешная запись
 * той же функции (другим правилом, бессрочно или снова «на время») заменяет прежний
 * таймер: старый возврат не сбросит новое значение. Неудачная запись таймер не трогает —
 * состояние машины не изменилось.
 *
 * Время — настенные часы (мс эпохи), чтобы ожидание переживало перезапуск процесса
 * ([encode]/[restore]). Если часы ушли назад раньше момента планирования, возврат
 * выполняется сразу: выключить раньше безопаснее, чем оставить подогрев на часы.
 *
 * «Выключить, когда…» от настенных часов не зависит: [takeUntil] получает значения сигналов и
 * монотонное время. Условие хранится здесь копией, поэтому выключение сработает, даже если
 * правило за это время выключили или удалили.
 *  - выключаем, когда условие держится [UNTIL_HOLD_MS] подряд на свежих данных;
 *  - машина сама показывает «выкл» [OFF_CONFIRM_MS] подряд — выключили вручную или функция
 *    сбросилась при выключении машины: ожидание снимается, следующее ручное включение не трогаем;
 *  - после отправки «выкл» ждём подтверждения статусом, без него повторяем, всего [MAX_SENT] раз;
 *  - команда не прошла — повтор через минуту, после [FAST_ATTEMPTS] неудач раз в 10 минут.
 */
class FeatureReverts {

    /** Ожидающий возврат: функция [feature] со значением [value] вернётся в [revertTo] в [dueAtMs]. */
    data class Pending(
        val feature: String,
        val value: Double,
        val revertTo: Double,
        val scheduledAtMs: Long,
        val dueAtMs: Long,
        val ruleId: String,
        val attempts: Int = 0,
        /** Условие выключения; null — только по времени. */
        val until: Condition? = null,
        /** Сколько раз «выкл» уже отправлено и ждёт подтверждения статусом. */
        val sent: Int = 0,
        /** Ручной запуск («Проверить»): дать увидеть результат, прежде чем выключать. В файл не пишется. */
        val manual: Boolean = false
    ) {
        /** Есть ли срок по часам. */
        val timed: Boolean get() = dueAtMs != NO_DUE

        /** Действие возврата для исполнителя. */
        val action: Action.Feature get() = Action.Feature(feature, revertTo)
    }

    /** Итог [takeUntil]: что выключить сейчас и какие ожидания сняты (с причиной для журнала). */
    data class UntilResult(val release: List<Pending>, val dropped: List<Pair<Pending, Drop>>)

    enum class Drop { ALREADY_OFF, CONFIRMED, UNCONFIRMED }

    /** Счётчики в монотонном времени; после перезапуска процесса начинаются заново. */
    private class Watch {
        var firstSeen = -1L
        var trueSince = -1L
        var offSince = -1L
        var nextTryAt = Long.MIN_VALUE
    }

    private val pending = LinkedHashMap<String, Pending>()
    private val watch = HashMap<String, Watch>()

    /** Меняется при каждом изменении списка — рантайм пишет файл только при изменении. */
    @Volatile var version: Long = 0L
        private set

    /**
     * Результат выполнения действия. @return запланированный возврат или null
     * (не функция, не «на время», возврат невозможен, действие не выполнено).
     */
    @Synchronized
    fun onExecuted(ruleId: String, action: Action, ok: Boolean, nowMs: Long, manual: Boolean = false): Pending? {
        if (action !is Action.Feature || !ok) return null
        val f = ScenarioFeatures.byId(action.feature) ?: return null
        val removed = pending.remove(f.id) != null
        watch.remove(f.id)
        val back = if (action.durationMs > 0 || action.until != null) ScenarioFeatures.revertValue(f, action.value) else null
        if (back == null) {
            if (removed) version++
            return null
        }
        val due = if (action.durationMs > 0) nowMs + action.durationMs else NO_DUE
        val p = Pending(f.id, action.value, back, nowMs, due, ruleId, until = action.until, manual = manual)
        pending[f.id] = p
        version++
        return p
    }

    /** Наступившие возвраты; они удаляются из ожидания (повтор — через [retry]). */
    @Synchronized
    fun takeDue(nowMs: Long): List<Pending> {
        val due = pending.values.filter {
            it.timed && (it.dueAtMs <= nowMs || nowMs < it.scheduledAtMs - CLOCK_SLACK_MS)
        }
        if (due.isEmpty()) return emptyList()
        due.forEach { pending.remove(it.feature); watch.remove(it.feature) }
        version++
        return due
    }

    /**
     * Возврат не выполнился — повторить через [RETRY_MS], не больше [MAX_ATTEMPTS] раз.
     * Если за это время функцию записали заново, повтор не нужен (у неё новый таймер или
     * бессрочное значение). @return true — повтор запланирован.
     */
    @Synchronized
    fun retry(p: Pending, nowMs: Long): Boolean {
        if (p.attempts + 1 >= MAX_ATTEMPTS || pending.containsKey(p.feature)) return false
        pending[p.feature] = p.copy(attempts = p.attempts + 1, scheduledAtMs = nowMs, dueAtMs = nowMs + RETRY_MS)
        version++
        return true
    }

    /**
     * Что выключить по условию [Pending.until]. [values] — значения этого тика (пусто — свежих
     * данных нет, отсчёт начинается заново), [monoMs] — `elapsedRealtime`. Ожидание остаётся в
     * списке до [released] или снятия: сбой между командой и записью файла его не теряет.
     */
    @Synchronized
    fun takeUntil(values: Map<String, Double>, monoMs: Long): UntilResult {
        val release = ArrayList<Pending>()
        val dropped = ArrayList<Pair<Pending, Drop>>()
        for (p in pending.values.toList()) {
            val until = p.until ?: continue
            val w = watch.getOrPut(p.feature) { Watch() }
            if (values.isEmpty()) {
                w.trueSince = -1L
                w.offSince = -1L
                continue
            }
            if (w.firstSeen < 0) w.firstSeen = monoMs
            val off = ScenarioFeatures.isOff(p.feature, values)
            if (p.sent > 0) {
                // «Выкл» отправлено: статус подтвердил — готово, нет — повторить.
                if (off == true) dropped += p to Drop.CONFIRMED
                else if (monoMs - w.firstSeen >= CONFIRM_WAIT_MS) {
                    if (off == null || p.sent >= MAX_SENT) dropped += p to Drop.UNCONFIRMED
                    else if (monoMs >= w.nextTryAt) release += p
                }
                continue
            }
            // Статус отстаёт от команды: сразу после включения он ещё показывает «выкл».
            if (monoMs - w.firstSeen < (if (p.manual) MANUAL_GRACE_MS else GRACE_MS)) continue
            if (off == true) {
                if (w.offSince < 0) w.offSince = monoMs
                if (monoMs - w.offSince >= OFF_CONFIRM_MS) {
                    dropped += p to Drop.ALREADY_OFF
                    continue
                }
            } else w.offSince = -1L
            val known = until.signals().all { readSignal(values, it)?.isNaN() == false }
            if (known && until.eval(values)) {
                if (w.trueSince < 0) w.trueSince = monoMs
                if (monoMs - w.trueSince >= UNTIL_HOLD_MS && monoMs >= w.nextTryAt) release += p
            } else w.trueSince = -1L
        }
        dropped.forEach { (p, _) -> pending.remove(p.feature); watch.remove(p.feature) }
        if (dropped.isNotEmpty()) version++
        return UntilResult(release, dropped)
    }

    /**
     * Команда «выкл» по условию выполнена ([ok]) или нет. Функцию успели записать заново —
     * ничего не меняем: у неё уже своё ожидание.
     */
    @Synchronized
    fun released(p: Pending, ok: Boolean, monoMs: Long) {
        if (pending[p.feature] != p) return
        version++
        val w = Watch()
        if (ok) {
            pending[p.feature] = p.copy(sent = p.sent + 1)
        } else {
            val n = p.attempts + 1
            pending[p.feature] = p.copy(attempts = n)
            // Отсчёт «условие держится» не теряем: ждём только паузу между попытками.
            w.firstSeen = watch[p.feature]?.firstSeen ?: monoMs
            w.trueSince = watch[p.feature]?.trueSince ?: -1L
            w.nextTryAt = monoMs + if (n < FAST_ATTEMPTS) RETRY_MS else SLOW_RETRY_MS
        }
        watch[p.feature] = w
    }

    /** Есть ожидания по условию: без потока машины они не сработают. */
    @Synchronized
    fun hasUntil(): Boolean = pending.values.any { it.until != null }

    @Synchronized
    fun pending(): List<Pending> = pending.values.toList()

    @Synchronized
    fun clear() {
        if (pending.isEmpty()) return
        pending.clear()
        watch.clear()
        version++
    }

    @Synchronized
    fun encode(): String = MiniJson.write(
        linkedMapOf(
            "v" to 1,
            "pending" to pending.values.map {
                linkedMapOf<String, Any?>(
                    "feature" to it.feature, "value" to it.value, "revertTo" to it.revertTo,
                    "scheduledAt" to it.scheduledAtMs, "rule" to it.ruleId, "attempts" to it.attempts
                ).also { m ->
                    if (it.timed) m["dueAt"] = it.dueAtMs
                    it.until?.let { c -> m["until"] = RuleStore.conditionToMap(c) }
                    if (it.sent > 0) m["sent"] = it.sent
                }
            }
        )
    )

    /** Чтение файла ожидания; битые элементы пропускаются, неизвестные функции — тоже. */
    @Synchronized
    fun restore(json: String) {
        val root = MiniJson.parse(json) as? Map<*, *> ?: return
        val list = root["pending"] as? List<*> ?: return
        pending.clear()
        watch.clear()
        list.forEach { item ->
            val m = item as? Map<*, *> ?: return@forEach
            val feature = m["feature"] as? String ?: return@forEach
            if (ScenarioFeatures.byId(feature) == null) return@forEach
            val value = (m["value"] as? Number)?.toDouble() ?: return@forEach
            val back = (m["revertTo"] as? Number)?.toDouble() ?: return@forEach
            val at = (m["scheduledAt"] as? Number)?.toLong() ?: return@forEach
            @Suppress("UNCHECKED_CAST")
            val until = (m["until"] as? Map<String, Any?>)
                ?.let { u -> runCatching { RuleStore.conditionFromMap(u) }.getOrNull() }
            // Без срока и без понятного условия возвращать не по чему.
            val due = (m["dueAt"] as? Number)?.toLong() ?: if (until != null) NO_DUE else return@forEach
            pending[feature] = Pending(
                feature, value, back, at, due,
                m["rule"] as? String ?: "",
                (m["attempts"] as? Number)?.toInt() ?: 0,
                until, (m["sent"] as? Number)?.toInt() ?: 0
            )
        }
        version++
    }

    companion object {
        /** Пауза перед повтором неудачного возврата. */
        const val RETRY_MS = 60_000L
        const val MAX_ATTEMPTS = 3

        /** Допуск на подстройку часов (GPS/сеть), прежде чем считать, что время ушло назад. */
        const val CLOCK_SLACK_MS = 60_000L

        /** Срока по часам нет: только условие [Pending.until]. */
        const val NO_DUE = Long.MAX_VALUE

        /** Условие выключения должно держаться столько: один выброс датчика не выключает. */
        const val UNTIL_HOLD_MS = 10_000L

        /** Не решать раньше после включения: статус машины отстаёт от команды. */
        const val GRACE_MS = 15_000L
        /** То же после «Проверить»: успеть увидеть, что подогрев включился. */
        const val MANUAL_GRACE_MS = 60_000L

        /** Сколько статус «выкл» должен держаться, чтобы считать функцию уже выключенной. */
        const val OFF_CONFIRM_MS = 10_000L

        /** Сколько ждать статуса «выкл» после команды и сколько раз её отправлять. */
        const val CONFIRM_WAIT_MS = 20_000L
        const val MAX_SENT = 3

        /** Неудачные команды: столько раз через минуту, дальше раз в [SLOW_RETRY_MS]. */
        const val FAST_ATTEMPTS = 10
        const val SLOW_RETRY_MS = 600_000L
    }
}

/**
 * Исполнитель-обёртка: выполняет действие через [inner] и сообщает [reverts] о результате,
 * чтобы «включить на время» запланировало возврат, а новая запись функции отменила старый.
 * Тем же исполнителем пользуются рантайм и ручной запуск («Проверить»).
 */
class RevertingActionSink(
    private val inner: ActionSink,
    private val reverts: FeatureReverts,
    private val manual: Boolean = false,
    private val clock: () -> Long = System::currentTimeMillis
) : ActionSink {

    private val detail = ThreadLocal<String?>()

    override fun execute(ruleId: String, action: Action): Boolean {
        val ok = inner.execute(ruleId, action)
        val base = inner.lastDetail()
        val p = reverts.onExecuted(ruleId, action, ok, clock(), manual)
        detail.set(
            if (p == null) base
            else listOfNotNull(
                base,
                if (p.timed) "через ${ScenarioLabels.durationText(p.dueAtMs - p.scheduledAtMs).removePrefix("на ")} — " +
                    ScenarioFeatures.OFF_LABEL else null,
                p.until?.let { "${ScenarioFeatures.OFF_LABEL}, когда ${ScenarioLabels.conditionText(it)}" }
            ).joinToString("; ")
        )
        return ok
    }

    override fun lastDetail(): String? = detail.get()
}
