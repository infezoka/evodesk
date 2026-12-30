package com.evolute.evodeck.core.climate

import android.content.Context
import com.evolute.evodeck.core.Deadline
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.compat.WriteGate
import com.evolute.evodeck.core.learn.LearnedCommands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Управление климатом через **записываемые вендорские CarProperty**.
 *
 * Проверено на машине 2026-12-12:
 *  - уставка `0x21600285` (float) → статус `0x216004b5` (AUTO при прямой записи не
 *    выключается — проверено: `0x214004b9` остался 1);
 *  - клавиши (нажать = 1, пауза, 0):
 *      `0x21400364` питание → `0x214004ba`,
 *      `0x21400363` обогрев заднего стекла и зеркал (вместе) → `0x214004a5`,
 *      `0x21400366` обдув стекла (тумблер; `s 0` не выключает, 2026-12-19) → `0x214004b7`,
 *      `0x2140035b` AUTO → `0x214004b9`,
 *      `0x21400359` A/C → `0x214004bc`,
 *      `0x21400367` забор воздуха → `0x214004b8`,
 *      `0x2140035c/5d` вентилятор вверх/вниз → `0x214004ad`.
 *  - режим обдува `0x21400362` — **код режима** ([Airflow.keyCode]: 1/3/5/7), не нажатие:
 *    пишем код, держим [HOLD_MODE_MS], пишем 0 → `0x214004ae` (2026-12-19).
 *  Длительность: POWER/REAR/AUTO/AIRLET/DEFROST — 1000 мс (300 не срабатывает у части),
 *  A/C и шаг вентилятора — 300 мс.
 */
object CarPropTransport {
    const val FAN_UP = "0x2140035c"
    const val FAN_DOWN = "0x2140035d"
    const val FAN_STATUS = "0x214004ad"
    const val DEFROST = "0x21400366"
    const val AUTO_KEY = "0x2140035b"
    const val AC_KEY = "0x21400359"
    const val MODE_KEY = "0x21400362"
    const val AIRLET_KEY = "0x21400367"
    /** IVI_OFFKEY: питание климата целиком (тумблер). */
    const val POWER_KEY = "0x21400364"
    /** IVI_REARDEFROSTKEY: обогрев заднего стекла и зеркал (тумблер). */
    const val REAR_DEFROST_KEY = "0x21400363"

    /** FIFO постоянного демона климата ([EvoHvacDaemon] в `native/src`). */
    const val FIFO = "/data/local/tmp/evodeck/hvac.fifo"

    /** Состояние, которое демон публикует после нажатия (`fan=<уровень UI 1…9>`). */
    const val STATE = "/data/local/tmp/evodeck/hvacd.state"

    /** Удержание ступенчатых клавиш (вентилятор): проверено на машине. */
    const val HOLD_STEP_MS = 300

    /**
     * Удержание клавиш-переключателей и режимов (AUTO, питание, обогрев заднего
     * стекла, обдув, забор воздуха): 300 мс не срабатывает — проверено 2026-12-12
     * (жалоба «дует в лицо» после нажатия обдува).
     */
    const val HOLD_KEY_MS = 1_000

    /** AUTO — полноценный клик; совпадает с [HOLD_KEY_MS], оставлено для совместимости. */
    const val HOLD_AUTO_MS = HOLD_KEY_MS

    /** A/C и шаг вентилятора — короткий клик. */
    const val HOLD_TOGGLE_MS = HOLD_STEP_MS

    /**
     * Код режима держим столько: 100–1000 мс срабатывали одинаково (2026-12-19);
     * 300 мс — с запасом на цикл CAN и без задержки серии нажатий.
     */
    const val HOLD_MODE_MS = 300

    /** Клавиши-переключатели: пишем 1, ждём, пишем 0. */
    fun pressKey(key: String): String? = when (key) {
        "ID_HVAC_AUTO_ON" -> AUTO_KEY
        "ID_HVAC_AC_ON" -> AC_KEY
        "ID_HVAC_RECIRCLE" -> AIRLET_KEY
        "ID_HVAC_POWER_ON" -> POWER_KEY
        "ID_HVAC_REAR_DEFROST" -> REAR_DEFROST_KEY
        // Обдув стекла — тоже тумблер: прямая запись 1 включала, но 0 не выключал, и
        // повторная 1 без фронта ничего не делала («запускается и возвращается»).
        "ID_HVAC_DEFROST_NOW" -> DEFROST
        else -> null
    }

    /** Код `0x21400362` для значения ключа ID_HVAC_BLOWER_MODE; null — режим не выставляется. */
    fun airflowCode(value: String): Int? =
        value.trim().toDoubleOrNull()?.toInt()?.let { Airflow.fromAdapter(it) }
            ?.takeIf { it.settable }?.keyCode

    /**
     * Строки FIFO режима обдува: код → (пауза [HOLD_MODE_MS] держит транспорт) → 0.
     * Сброс в 0 обязателен: следующий запрос того же режима должен дать фронт.
     */
    fun airflowLines(value: String): List<String>? {
        val code = airflowCode(value) ?: return null
        return listOf("s $MODE_KEY 0 int $code", "s $MODE_KEY 0 int 0")
    }

    /**
     * Замок `0x21400362` на процесс: код → удержание → 0 выполняются целиком под ним.
     * Внешний `withTimeout` контроллера не прерывает блокирующий IO, и без замка «хвост»
     * старой команды (запись 0) мог прийти уже после кода новой и оборвать её. Общий для
     * карточки, руля, сценариев и любых экземпляров [CarPropClimateTransport].
     */
    private val MODE_LOCK = java.util.concurrent.locks.ReentrantLock(true)

    /**
     * Последовательность режима обдува под [MODE_LOCK]: код, пауза [holdMs], сброс в 0
     * (повтор сброса один раз). [send] — отправка строки демону, [sleep] — пауза
     * (в тестах — фейки). Не принят код — сброс не шлём (кода в свойстве нет).
     */
    internal fun airflowSequence(
        lines: List<String>,
        send: (String) -> HvacDaemonClient.Reply,
        sleep: (Long) -> Unit,
        holdMs: Long = HOLD_MODE_MS.toLong()
    ): TransportReply {
        require(lines.size == 2) { "режим обдува: ожидаются код и сброс" }
        MODE_LOCK.lock()
        try {
            val r = send(lines[0])
            if (!r.ok) return TransportReply(false, "демон климата не принял режим обдува: ${r.detail}")
            sleep(holdMs)
            var rel = send(lines[1])
            if (!rel.ok) rel = send(lines[1])
            return TransportReply(
                true,
                if (rel.ok) r.detail else "${r.detail}; сброс кода не подтверждён: ${rel.detail}"
            )
        } finally {
            MODE_LOCK.unlock()
        }
    }

    /** Функция обучения, чья команда стоит за ключом: по ней ищется проверенный номер этой машины. */
    fun action(key: String): String? = when (key) {
        "ID_HVAC_AUTO_ON" -> "climate.auto"
        "ID_HVAC_AC_ON" -> "climate.ac"
        "ID_HVAC_RECIRCLE" -> "climate.recirc"
        "ID_HVAC_POWER_ON" -> "climate.power"
        "ID_HVAC_REAR_DEFROST" -> "glass.rear_heat"
        "ID_HVAC_DEFROST_NOW" -> "glass.front_defrost"
        "ID_HVAC_BLOWER_LEVEL" -> "climate.fan"
        "ID_HVAC_BLOWER_MODE" -> "climate.airflow"
        "ID_HVAC_TEMP_FL" -> "climate.temp"
        "ID_HVAC_TEMP_FR" -> "climate.temp_pass"
        else -> null
    }

    /** Все строки FIFO для ключа (обдув — две записи), null — нет подтверждённой команды. */
    fun fifoLines(key: String, value: String): List<String>? =
        if (key == "ID_HVAC_BLOWER_MODE") airflowLines(value) else fifoLine(key, value)?.let(::listOf)

    /** Сколько держать клавишу: A/C — 300 мс, остальным переключателям нужно 1 с. */
    fun holdMs(key: String): Int = when (pressKey(key)) {
        AC_KEY -> HOLD_TOGGLE_MS
        null -> HOLD_STEP_MS
        else -> HOLD_KEY_MS
    }

    /** Ключ климата → (свойство, area, тип) для прямой записи значения. */
    data class Prop(val id: String, val area: Int, val type: String)

    fun map(key: String): Prop? = when (key) {
        "ID_HVAC_TEMP_FL" -> Prop("0x21600285", 0, "float")
        "ID_HVAC_TEMP_FR" -> Prop("0x21600284", 0, "float")
        else -> null
    }

    /** Строка FIFO «нажатие»: `p <id> <hold_ms>` — паузу держит демон. */
    fun fifoPress(id: String, holdMs: Int = HOLD_STEP_MS): String = "p $id $holdMs"

    fun fifoPressKey(key: String): String? =
        pressKey(key)?.let { fifoPress(it, holdMs(key)) }

    /** Строка FIFO «прямая запись»: `s <id> <area> <type> <value>`. */
    fun fifoSet(key: String, value: String): String? {
        val p = map(key) ?: return null
        val v = normalize(p, value) ?: return null
        return "s ${p.id} ${p.area} ${p.type} $v"
    }

    /** Строка FIFO для ключа; null — вентилятор (направление) или неизвестный ключ. */
    fun fifoLine(key: String, value: String): String? =
        fifoPressKey(key) ?: fifoSet(key, value)

    /**
     * Запасной путь (legacy EvoCar) допустим только для прямых записей (`s`). Нажатие
     * (`p`) не повторяем: `printf` мог не подтвердиться уже после того, как демон нажал
     * клавишу, и повтор превратился бы в двойное нажатие.
     */
    fun fallbackAllowed(line: String): Boolean = line.trimStart().startsWith("s ")

    fun commands(key: String, value: String): List<List<String>>? {
        val p = map(key) ?: return null
        val v = normalize(p, value) ?: return null
        return listOf(listOf("set", p.id, p.area.toString(), p.type, v))
    }

    fun command(key: String, value: String): List<String>? = commands(key, value)?.firstOrNull()

    /** Сколько шагов вентилятора допускаем за одну команду: защита от «залипшего» readback. */
    const val FAN_MAX_STEPS = 8

    /**
     * Один шаг вентилятора к абсолютной цели; null — цель уже достигнута.
     *
     * Раньше при `target == current` возвращался [FAN_UP], и пресет («вентилятор 3»)
     * при уже включённой третьей ступени поднимал уровень на единицу. Пресеты шлют
     * абсолютную цель, поэтому равенство — это no-op без нажатия.
     */
    fun fanCommand(target: Int, current: Int): String? = when {
        target > current -> FAN_UP
        target < current -> FAN_DOWN
        else -> null
    }

    /**
     * Раскладка шагов до абсолютной цели (чистая функция для тестов): пустой список —
     * нажимать нечего. Больше [FAN_MAX_STEPS] шагов за команду не планируем.
     */
    fun fanSteps(target: Int, current: Int, limit: Int = FAN_MAX_STEPS): List<String> {
        val dir = fanCommand(target, current) ?: return emptyList()
        val n = kotlin.math.abs(target - current).coerceAtMost(limit.coerceIn(0, FAN_MAX_STEPS))
        return List(n) { dir }
    }

    private fun normalize(p: Prop, value: String): String? =
        if (p.type == "float") {
            value.trim().toDoubleOrNull()?.toString()
        } else {
            value.trim().toDoubleOrNull()?.toInt()?.toString()
        }
}

/**
 * Транспорт климата: пишет вендорские CarProperty через постоянный демон
 * ([EvoHvacDaemon], FIFO `/data/local/tmp/evodeck/hvac.fifo`).
 *
 * Команда теперь — одна строка в FIFO (один `adb shell`), «нажатие» (set 1 →
 * пауза → set 0) выполняет демон. Приложение не держит 1-секундную паузу, поэтому
 * серия быстрых нажатий не упирается в «предыдущая команда ещё выполняется».
 *
 * Запасной путь — прямой `EvoCar` через `evo-car.sh` (как раньше): используется
 * только для прямых записей (`s`) и только если демон не принял строку. Нажатия
 * (`p`: AUTO/A-C/вентилятор/обдув) не повторяются — потерянный ack не должен
 * превращаться в двойное нажатие.
 */
class CarPropClimateTransport(private val ctx: Context) : ClimateTransport {
    override val ready: Boolean = true

    private val app: Context = ctx.applicationContext

    /** Один общий клиент демона на процесс: у сценариев и карточки одна ADB-сессия. */
    private fun daemon(): HvacDaemonClient = HvacDaemon.shared(app)

    private fun run(vararg args: String): String =
        AdbShell(app).let { f ->
            try {
                // Legacy-путь тоже с коротким таймаутом: дефолтные 120 с вешали карточку.
                f.applyLocal(Deadline.after(LEGACY_TIMEOUT_MS), "evo-car.sh", *args)
            } finally {
                runCatching { f.close() }
            }
        }

    private fun evoCarLine(out: String): String =
        out.lineSequence().lastOrNull { it.contains("EVOCAR_") } ?: out.trim().take(200)

    override suspend fun set(key: String, value: String): TransportReply = withContext(Dispatchers.IO) {
        // До любых чтений у демона: на чужой раскладке не нужен и он.
        // Исключение — функция, чья команда проверена обучением: она уйдёт по своему номеру.
        val learned = LearnedCommands.usable(app, CarPropTransport.action(key))
        if (!learned) WriteGate.refusal()?.let { return@withContext TransportReply(false, it) }
        if (key == "ID_HVAC_BLOWER_LEVEL") return@withContext if (learned) learnedFan(value) else fan(value)
        if (key == "ID_HVAC_TEMP_FL") return@withContext (if (learned) learnedTemp(value) else temp(value)).also { noteTemp(value, it) }
        if (key == "ID_HVAC_BLOWER_MODE") return@withContext airflow(value)
        val line = CarPropTransport.fifoLine(key, value)
            ?: return@withContext TransportReply(false, "климат: для $key нет подтверждённой команды")
        val r = daemon().send(line)
        if (r.ok) return@withContext TransportReply(true, r.detail)
        // Нажатие (AUTO/A-C/обдув/забор) не повторяем: `printf` мог не подтвердиться уже
        // после того, как демон нажал клавишу.
        if (learned) return@withContext TransportReply(false, r.detail)
        if (!CarPropTransport.fallbackAllowed(line)) {
            return@withContext TransportReply(
                false,
                "демон климата не подтвердил нажатие: ${r.detail}; повтор не выполнялся"
            )
        }
        legacySet(key, value, r.detail)
    }

    /** Уставка по выученному номеру. AUTO не сторожим: [HvacDaemonClient.autoStatus] читает номер из кода, а он здесь чужой. */
    private fun learnedTemp(value: String): TransportReply {
        val line = CarPropTransport.fifoSet("ID_HVAC_TEMP_FL", value) ?: return TransportReply(false, "климат: неверная уставка")
        val r = daemon().send(line)
        return TransportReply(r.ok, r.detail)
    }

    /**
     * Вентилятор выученными клавишами. Уровень — из общего потока (номер там переведён), а не от демона: он читает номер из кода.
     * Нет свежего уровня или шаг его не изменил — дальше не жмём.
     */
    private fun learnedFan(value: String): TransportReply {
        val target = value.trim().toIntOrNull() ?: return TransportReply(false, "климат: неверная ступень вентилятора")
        fun level(): Int? = VehicleGateway.state.value.let { s ->
            s.raw[ClimateSignals.BLOWER_RAW]?.toInt()?.plus(1)
                ?.takeIf { s.receivedAtMs?.let { at -> android.os.SystemClock.elapsedRealtime() - at in 0..ClimateLimits.STALE_MS } == true }
        }
        var now = level() ?: return TransportReply(false, "климат: нет данных о текущем уровне вентилятора")
        var sent = 0
        for (id in CarPropTransport.fanSteps(target, now)) {
            val r = daemon().send(CarPropTransport.fifoPress(id, CarPropTransport.HOLD_STEP_MS))
            if (!r.ok) return TransportReply(sent > 0, "вентилятор: $sent шаг(ов), дальше отказ (${r.detail})")
            sent++
            val before = now
            val end = System.currentTimeMillis() + LEARNED_FAN_WAIT_MS
            while (System.currentTimeMillis() < end) {
                now = level() ?: break
                if (now != before) break
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return TransportReply(true, "вентилятор: $sent шаг(ов), прервано")
                }
            }
            if (now == target) break
            if (now == before) return TransportReply(true, "вентилятор: $sent шаг(ов), шаг не изменил уровень ($now), цель $target")
        }
        return TransportReply(true, "вентилятор $now ($sent шаг(ов))")
    }

    /** Здесь сходятся карточка, пресеты, сценарии и руль: что показано и что ушло — отдельными полями. */
    private fun noteTemp(value: String, reply: TransportReply) {
        val wire = value.trim().toDoubleOrNull() ?: return
        val t = ClimateSetpoint.load(app)
        if (reply.ok) ClimateCalibrationRuntime.onSent(wire, t.loopC)
        val c = ClimateCalibrationRuntime.calibration.value
        Journal.line(
            "Климат HVAC: wire=$wire ok=${reply.ok} bias=${t.biasC} loop=${t.loopC} (${t.loopReason.text}); " +
                ClimateCalibrationRuntime.displayLog(c) + "; ${c.live.condition.label}"
        )
    }

    /**
     * Уставка + сохранение AUTO. По опыту 22.12.2026 прямая запись `0x21600285`
     * в этой прошивке AUTO **не выключает** (`0x214004b9` остался 1 на 23/24/22/22.5),
     * но код на всякий случай возвращает AUTO той же клавишей, если прошивка
     * всё же сбросит его (как ожидалось по старой гипотезе).
     */
    private fun temp(value: String): TransportReply {
        val line = CarPropTransport.fifoSet("ID_HVAC_TEMP_FL", value)
            ?: return TransportReply(false, "климат: неверная уставка")
        // Сюда приходят и сценарии, минуя проверку карточки.
        ClimateSignals.setpointRefusal(VehicleGateway.state.value.raw)?.let { return TransportReply(false, it) }
        val d = daemon()
        val autoBefore = d.autoStatus()
        val r = d.send(line)
        if (!r.ok) {
            return if (CarPropTransport.fallbackAllowed(line)) {
                legacySet("ID_HVAC_TEMP_FL", value, r.detail)
            } else {
                TransportReply(false, "демон климата не принял уставку: ${r.detail}")
            }
        }
        var detail = r.detail
        if (autoBefore == 1 && d.autoStatus() == 0) {
            val key = CarPropTransport.fifoPressKey("ID_HVAC_AUTO_ON")
            val back = if (key != null) d.send(key) else null
            detail += if (back?.ok == true) "; AUTO возвращён" else "; AUTO не вернулся"
        }
        return TransportReply(true, detail)
    }

    /**
     * Абсолютная цель вентилятора (пресеты шлют уровень, а не «шаг»): нажимаем ровно
     * [CarPropTransport.fanSteps] шагов и после каждого читаем статус `0x214004ad`
     * (демон публикует его в [CarPropTransport.STATE]). Останавливаемся на цели, при
     * отсутствии readback и если шаг не изменил уровень (упёрлись в 1…9).
     */
    private fun fan(value: String): TransportReply {
        val target = value.trim().toIntOrNull()
            ?: return TransportReply(false, "климат: неверная ступень вентилятора")
        val d = daemon()
        // Всегда свежий уровень: кэш в 5 с после серии быстрых нажатий давал лишние шаги.
        // Демона ещё нет — уровень спросить не у кого: поднимаем, а не верим файлу прежнего.
        val known = d.fanLevel(fresh = true)
            ?: (if (d.ensureRunning()) d.fanLevel(fresh = true) else null)
            ?: return TransportReply(
                false,
                "климат: нет данных о текущем уровне вентилятора (0x214004ad)"
            )
        if (known == target) return TransportReply(true, "вентилятор уже $target")
        val steps = CarPropTransport.fanSteps(target, known)
        if (steps.isEmpty()) return TransportReply(true, "вентилятор уже $target")

        var level: Int? = known
        var sent = 0
        var stop: String? = null
        for (id in steps) {
            val r = d.send(CarPropTransport.fifoPress(id, CarPropTransport.HOLD_STEP_MS))
            if (!r.ok) {
                // Не повторяем шаг legacy-путём: ack мог потеряться уже после нажатия.
                return if (sent == 0) {
                    TransportReply(false, "демон климата не принял шаг: ${r.detail}")
                } else {
                    TransportReply(true, "вентилятор: $sent шаг(ов), дальше демон не ответил (${r.detail})")
                }
            }
            sent++
            val before = level
            val now = d.fanLevel(fresh = true)
            if (now == null) {
                stop = "нет readback после шага $sent"
                break
            }
            level = now
            if (now == target) return TransportReply(true, "вентилятор $target ($sent шаг(ов))")
            if (before != null && now == before) {
                stop = "шаг не изменил уровень ($now)"
                break
            }
        }
        val tail = stop?.let { ", $it" } ?: ""
        return TransportReply(true, "вентилятор: $sent шаг(ов), уровень ${level ?: "?"}, цель $target$tail")
    }

    /**
     * Режим обдува: код режима в `0x21400362`, пауза, затем 0 (см. [CarPropTransport.airflowLines]).
     * Сброс в 0 пробуем дважды: оставленный код заблокировал бы повтор того же режима.
     * Legacy-путь не используем: код режима — не уровень, повтор не нужен.
     * Вся последовательность — под замком [CarPropTransport.airflowSequence].
     */
    private fun airflow(value: String): TransportReply {
        val lines = CarPropTransport.airflowLines(value)
            ?: return TransportReply(false, "климат: этот режим обдува с ГУ не выставляется")
        val d = daemon()
        return CarPropTransport.airflowSequence(
            lines,
            send = { d.send(it) },
            sleep = { ms ->
                try {
                    Thread.sleep(ms)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        )
    }

    // ---- запасной путь: прямой EvoCar (только для `s`-команд) ----

    private fun legacySet(key: String, value: String, why: String): TransportReply {
        // Отказ предохранителя обходным путём не обойти.
        WriteGate.refusal()?.let { return TransportReply(false, it) }
        val args = CarPropTransport.command(key, value)
            ?: return TransportReply(false, "климат: для $key нет подтверждённой команды")
        val line = evoCarLine(run(*args.toTypedArray()))
        return TransportReply(line.contains("EVOCAR_SET"), "$line (демон: $why)")
    }

    private companion object {
        /** Короткий срок legacy-команды: прямой EvoCar — запасной путь, а не основной. */
        const val LEGACY_TIMEOUT_MS = 6_000L
        /** Поток приходит до раза в секунду. */
        const val LEARNED_FAN_WAIT_MS = 2_500L
    }
}
