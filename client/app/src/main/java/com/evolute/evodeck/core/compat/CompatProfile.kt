package com.evolute.evodeck.core.compat

import com.evolute.evodeck.core.DoorSignals
import com.evolute.evodeck.core.EngineSignals
import com.evolute.evodeck.core.RangeSignals
import com.evolute.evodeck.core.RpmCapture
import com.evolute.evodeck.core.VehicleGateway
import com.evolute.evodeck.core.climate.CarPropTransport
import com.evolute.evodeck.core.climate.ClimateSignals
import java.security.MessageDigest

/*
 * Профиль совместимости с прошивкой (docs/FIRMWARE-COMPAT.md). Чистая логика без Android.
 * Профиль только описывает машину: ID сигналов он сам не подменяет и в машину ничего не пишет.
 */

/** Прошивка ГУ: сборка и версии пакетов, от которых зависят функции. */
data class Firmware(val fingerprint: String, val packages: Map<String, String>) {
    /** Меняется при смене прошивки, любого из [PACKAGES] или правил проверки ([CompatCatalog.REVISION]). */
    val key: String by lazy {
        val text = "r${CompatCatalog.REVISION}|$fingerprint|" +
            packages.toSortedMap().entries.joinToString("|") { "${it.key}=${it.value}" }
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
    }

    /** Что изменилось относительно [old] — строки для журнала. */
    fun changesFrom(old: Firmware): List<String> = buildList {
        if (old.fingerprint != fingerprint) add("сборка ${old.fingerprint} → $fingerprint")
        (old.packages.keys + packages.keys).toSortedSet().forEach { p ->
            val a = old.packages[p] ?: "нет"
            val b = packages[p] ?: "нет"
            if (a != b) add("$p $a → $b")
        }
    }

    companion object {
        /** Каждый должен быть и в `<queries>` манифеста: иначе Android 11 скрывает пакет. */
        val PACKAGES = listOf(
            "com.android.systemui", "com.seres.adapter", "com.seres.avm", "com.seres.desktop", "com.seres.dialer",
            "com.seres.dvr", "com.seres.engineeringmode", "com.seres.hvac", "com.seres.launcher",
            "com.seres.media.listen", "com.seres.multimediaservice", "com.seres.publicadapter",
            "com.seres.settings", "com.ts.car.bluetooth.service"
        )
    }
}

/** Сигнал, на который рассчитывает EvoDeck. [name] — имя в таблице свойств прошивки, если известно. */
data class SignalNeed(val id: String, val title: String, val write: Boolean = false)

/**
 * Функция и её сигналы: нужен хотя бы один из [ids] или все ([all]). [learn] — действия «Обучения действиям», которыми
 * подбираются её команды (пусто — нельзя или это не команда).
 */
data class FeatureNeed(val title: String, val ids: List<String>, val all: Boolean = false, val learn: List<String> = emptyList())

/** Строка «Проверки прошивки»: [text] — понятная причина, [tech] — номера для журнала и разработчика. */
data class CompatProblem(val need: FeatureNeed, val text: String, val tech: String)

object CompatCatalog {
    /** Увеличить при изменении списков или правил [SignalCheck.classify]: профиль снимется заново. */
    const val REVISION = 3

    private val WRITES = linkedMapOf(
        "0x21600285" to "климат: уставка слева (команда)",
        "0x21600284" to "климат: уставка справа (команда)",
        CarPropTransport.POWER_KEY to "климат: питание (команда)",
        CarPropTransport.AUTO_KEY to "климат: AUTO (команда)",
        CarPropTransport.AC_KEY to "климат: A/C (команда)",
        CarPropTransport.MODE_KEY to "климат: обдув (команда)",
        CarPropTransport.DEFROST to "климат: стекло (команда)",
        CarPropTransport.REAR_DEFROST_KEY to "климат: заднее стекло (команда)",
        CarPropTransport.AIRLET_KEY to "климат: забор воздуха (команда)",
        CarPropTransport.FAN_UP to "климат: вентилятор + (команда)",
        CarPropTransport.FAN_DOWN to "климат: вентилятор − (команда)",
        "0x2140028d" to "сиденье: обогрев FL (команда)",
        "0x214002c1" to "обогрев руля (команда)",
        VehicleGateway.FOG_REQUEST_ID to "задние ПТФ (команда)",
        "0x21400340" to "двери: отпереть (команда)",
        "0x21400341" to "двери: запереть (команда)"
    )

    val SIGNALS: List<SignalNeed> by lazy {
        val out = LinkedHashMap<String, SignalNeed>()
        VehicleGateway.watchedNames().forEach { (id, n) -> if (id !in WRITES) out[id] = SignalNeed(id, n) }
        EngineSignals.RPM_CANDIDATES.forEach { out.putIfAbsent(it.id, SignalNeed(it.id, it.label)) }
        EngineSignals.COOLANT_CANDIDATES.forEach { out.putIfAbsent(it.id, SignalNeed(it.id, it.label)) }
        RangeSignals.ALL_IDS.forEach { out.putIfAbsent(it, SignalNeed(it, if (it == RangeSignals.FUEL_ID) "топливо %" else "запас хода")) }
        DoorSignals.ALL_IDS.forEach { out.putIfAbsent(it, SignalNeed(it, DoorSignals.byId(it)?.name ?: "двери")) }
        WRITES.forEach { (id, t) -> out[id] = SignalNeed(id, t, write = true) }
        out.values.toList()
    }

    private val CLIMATE_ACTIONS = listOf(
        "climate.power", "climate.auto", "climate.ac", "climate.recirc", "climate.airflow", "climate.fan",
        "climate.temp", "climate.temp_pass", "glass.rear_heat", "glass.front_defrost"
    )

    val FEATURES: List<FeatureNeed> by lazy {
        val b = RangeSignals.set(RangeSignals.DEFAULT)
        listOf(
            FeatureNeed("скорость", listOf("0x214028c2")),
            FeatureNeed("заряд батареи", listOf(EngineSignals.SOC_OR_12V_ID)),
            FeatureNeed("передача", listOf("0x21400149", "0x21400434")),
            FeatureNeed("обороты ДВС", listOf(VehicleGateway.ENGINE_RPM_ID)),
            FeatureNeed("педаль газа", listOf(VehicleGateway.ACCEL_POS_ID)),
            FeatureNeed("температура ОЖ", listOf(EngineSignals.DEFAULT_COOLANT)),
            FeatureNeed("уровень топлива", listOf(RangeSignals.FUEL_ID)),
            FeatureNeed("запас хода", b.ids, all = true),
            FeatureNeed("климат: уставка на карточке", listOf(ClimateSignals.TARGET_FL)),
            FeatureNeed("климат: температура салона", listOf(ClimateSignals.IN_CAR)),
            FeatureNeed("климат: температура на улице", listOf(ClimateSignals.OUTSIDE)),
            FeatureNeed("климат: состояние кнопок", listOf(ClimateSignals.POWER, ClimateSignals.AUTO, ClimateSignals.BLOWER_RAW, ClimateSignals.AC_IND), all = true),
            FeatureNeed("климат: команды", WRITES.filterValues { it.startsWith("климат") }.keys.toList(), all = true, learn = CLIMATE_ACTIONS),
            FeatureNeed("двери и багажник", (DoorSignals.DOOR_CANDIDATES + DoorSignals.TRUNK_CANDIDATES).map { it.id }, all = true),
            FeatureNeed("замок дверей: команды", listOf("0x21400340", "0x21400341"), all = true),
            FeatureNeed("обогрев сидений: команда", listOf("0x2140028d"), learn = listOf("seat.heat.fl")),
            FeatureNeed("обогрев руля: команда", listOf("0x214002c1"), learn = listOf("steering.heat")),
            FeatureNeed("задние ПТФ: команда", listOf(VehicleGateway.FOG_REQUEST_ID), learn = listOf("light.rear_fog")),
            FeatureNeed("педаль тормоза", listOf(VehicleGateway.BRAKE_ID))
        )
    }

    /** Имена всех наших ID в проверенной прошивке. */
    val NAMES: Map<String, String> get() = ReferenceNames.NAMES
}

/** Почему сигнал работает или нет. */
enum class SignalState(val label: String) {
    OK("есть"),
    SILENT("есть в списке машины, но значения нет"),
    DENIED("есть в списке, доступ закрыт"),
    ACCESS("есть в списке, но запись не разрешена"),
    MOVED("под этим именем другой ID"),
    REUSED("ID теперь занят другим сигналом"),
    UNSURE("номер не подтверждён: таблицы имён нет, раскладка другая"),
    ABSENT("машина не отдаёт"),
    UNKNOWN("не проверялось")
}

data class SignalResult(val need: SignalNeed, val state: SignalState, val detail: String = "")

/** Разобранный `EvoCar dump`: все свойства с правом доступа, значения и ошибки — только наших ID. */
data class PropDump(
    /** ID → access (1 чтение, 2 запись, 3 оба; 0 — не прочитан). */
    val access: Map<String, Int>,
    val values: Map<String, Double>,
    val errors: Map<String, String>,
    /** Все числовые значения; на диск идут только [PropTables.values]. */
    val all: Map<String, Double> = emptyMap()
) {
    companion object {
        /** Меньше — не список машины, а обрывок: права, SELinux или CarService ещё не готов. */
        const val MIN_PROPS = 100

        private val DUMP = Regex("^EVOCAR_DUMP id=(0x[0-9a-fA-F]+) .*?\\baccess=(\\S+)")
        private val ERROR = Regex("^EVOCAR_VALUE_ERROR id=(0x[0-9a-fA-F]+) area=\\S+ (.*)$")

        /** Причина отказа — исключением: снимок без конца или слишком короткий сравнивать нельзя. */
        fun parse(text: String, known: Set<String>): PropDump {
            val access = LinkedHashMap<String, Int>()
            val errors = LinkedHashMap<String, String>()
            text.lineSequence().forEach { raw ->
                val line = raw.trim()
                DUMP.find(line)?.let { m ->
                    access[m.groupValues[1].lowercase()] = m.groupValues[2].toIntOrNull() ?: 0
                    return@forEach
                }
                ERROR.find(line)?.let { m ->
                    val id = m.groupValues[1].lowercase()
                    if (id in known) errors.putIfAbsent(id, m.groupValues[2].trim().take(120))
                }
            }
            val fail = text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("EVOCAR_FAIL") }
            require(fail == null) { fail.orEmpty().take(160) }
            require(text.lineSequence().any { it.trim() == RpmCapture.DUMP_END }) { "список свойств оборван (${access.size})" }
            require(access.size >= MIN_PROPS) { "CarService отдал только ${access.size} свойств" }
            // Зона ≠ 0 хранится как 0x…@N: для «есть ли значение» годится любая.
            val all = RpmCapture.parseDump(text).entries
                .groupBy({ it.key.substringBefore('@') }, { it.value }).mapValues { it.value.first() }
            return PropDump(access, all.filterKeys { it in known }, errors, all)
        }
    }
}

object SignalCheck {

    private val DENIED = Regex("ACCESS_DENIED|SecurityException|not allowed|[Pp]ermission|code[ =:]*4\\b")

    /**
     * [live] — ID, значения которых пришли в рабочем потоке; [dump] null — свойства не читались;
     * [known] — имя этого ID раньше ([PropTables.ALIAS] между синонимами); [names] — таблица нынешней.
     *
     * Имя сверяется первым: после перенумерации старый ID может отвечать, но уже другим сигналом.
     */
    fun classify(
        need: SignalNeed, dump: PropDump?, live: Set<String>,
        known: String?, names: Map<String, String>, ids: Map<String, String> = PropTables.ids(names)
    ): SignalResult {
        // Имени нет, номер свободен: отвечает он или нет, а чей он, таблица не подтвердила.
        val nameless = if (known != null && names.size >= CarLayout.MIN_TABLE && names[need.id] == null &&
            PropTables.aliases(known).none { it in ids }) "имени $known в таблице нет" else ""
        fun r(s: SignalState, d: String = "") = SignalResult(need, s, d.ifEmpty { nameless })
        val movedTo = PropTables.movedTo(need.id, known, ids)
        // Команду по новому номеру не шлём (WriteGate), а чтение [CarIds] переводит — проверяем уже новый номер.
        if (movedTo != null && need.write) return r(SignalState.MOVED, movedTo)
        if (movedTo != null) {
            val id = movedTo.substringAfter(" = ")
            return classify(need.copy(id = id), dump, emptySet(), null, names, ids)
                .copy(need = need, detail = movedTo)
        }
        val id = need.id
        val now = names[id]
        if (known != null && now != null && PropTables.aliases(known).none { it in PropTables.aliases(now) })
            return r(SignalState.REUSED, "был $known, стал $now")
        if (!need.write && id in live) return r(SignalState.OK)
        if (dump == null) return r(SignalState.UNKNOWN)
        val access = dump.access[id] ?: return r(SignalState.ABSENT)
        if (need.write) return if (access == 0 || access and 2 != 0) r(SignalState.OK) else r(SignalState.ACCESS, "access=$access")
        if (dump.values[id] != null || dump.all[id] != null) return r(SignalState.OK)
        val err = dump.errors[id].orEmpty()
        return when {
            access == 2 -> r(SignalState.DENIED, "только запись")
            DENIED.containsMatchIn(err) -> r(SignalState.DENIED, err)
            else -> r(SignalState.SILENT, err)
        }
    }

    fun all(dump: PropDump?, live: Set<String>, oldNames: Map<String, String>, names: Map<String, String>): List<SignalResult> {
        val ids = PropTables.ids(names)
        val unsure = CarLayout.unsure(names, dump?.access?.keys.orEmpty())
        return CompatCatalog.SIGNALS.map {
            if (it.id in unsure) return@map SignalResult(it, SignalState.UNSURE)
            // Справочник первым: таблица прошлой прошивки сама могла быть уже с другой раскладкой.
            val ref = CompatCatalog.NAMES[it.id]
            val old = oldNames[it.id]
            classify(it, dump, live, ref ?: old, names, ids)
        }
    }

    /** Недоступная функция и причина; null — работает или не проверялась. */
    fun problem(f: FeatureNeed, results: Map<String, SignalResult>): String? {
        val rs = f.ids.mapNotNull { results[it] }
        val bad = rs.filter { it.state != SignalState.OK && it.state != SignalState.UNKNOWN }
        val broken = if (f.all) bad.isNotEmpty() else rs.isNotEmpty() && bad.size == rs.size
        if (!broken) return null
        return "${f.title}: " + bad.groupBy { it.state }.entries.joinToString("; ") { (s, l) ->
            "${s.label} — " + l.joinToString(" ") { it.need.id + if (it.detail.isEmpty()) "" else " (${it.detail})" }
        }
    }
}

/** То же, что [SignalCheck.problem], словами для владельца: что не работает, почему и что с этим делать. */
object ProblemText {
    private const val NOT_CAR = "EvoDeck по старому не шлёт: команда могла бы попасть в другой узел."

    fun of(f: FeatureNeed, results: Map<String, SignalResult>): CompatProblem? {
        val tech = SignalCheck.problem(f, results) ?: return null
        val bad = f.ids.mapNotNull { results[it] }.filter { it.state != SignalState.OK && it.state != SignalState.UNKNOWN }
        val command = bad.any { it.need.write }
        val states = bad.map { it.state }.toSet()
        val why = when {
            command && (SignalState.MOVED in states || SignalState.REUSED in states) ->
                "у команды в этой прошивке другой номер. $NOT_CAR " +
                    if (f.learn.isNotEmpty()) "Пройдите «Обучение действиям» и нажмите «Проверить команду»."
                    else "Подобрать её обучением нельзя: замки и двери в список разрешённых не входят."
            command && SignalState.UNSURE in states -> "номера команд в этой прошивке неизвестны. $NOT_CAR"
            command && SignalState.ACCESS in states -> "машина не принимает эту команду"
            command -> "такой команды в этой машине нет"
            SignalState.REUSED in states -> "под прежним номером теперь другой сигнал, EvoDeck его не показывает"
            SignalState.UNSURE in states -> "номер в этой прошивке неизвестен, чужое значение EvoDeck не показывает. " +
                "Отправьте логи разработчику"
            SignalState.ABSENT in states -> "машина не отдаёт этот сигнал"
            SignalState.DENIED in states -> "машина не даёт читать этот сигнал"
            else -> "сигнал есть, но значения сейчас нет. Проверьте ещё раз на заведённой машине"
        }
        return CompatProblem(f, "${f.title.replaceFirstChar { it.uppercase() }} — $why", tech)
    }
}

/** Профиль машины: переживает перезапуск, действителен только для своего [Firmware.key]. */
data class CompatProfile(
    val firmware: Firmware,
    val app: String,
    /** Когда прочитан список свойств; 0 — ещё не читался. */
    val probedAt: Long = 0L,
    val propCount: Int = 0,
    /** Чем кончилась последняя проверка, если не удалась. */
    val error: String = "",
    val states: Map<String, Pair<SignalState, String>> = emptyMap()
) {
    val results: Map<String, SignalResult> by lazy {
        CompatCatalog.SIGNALS.mapNotNull { n -> states[n.id]?.let { n.id to SignalResult(n, it.first, it.second) } }.toMap()
    }

    /** ID, которые есть в списке машины (со значением или без). */
    val presentIds: Set<String> get() = states.filterValues { it.first != SignalState.ABSENT && it.first != SignalState.MOVED && it.first != SignalState.UNSURE && it.first != SignalState.UNKNOWN }.keys

    val problems: List<String> by lazy { CompatCatalog.FEATURES.mapNotNull { SignalCheck.problem(it, results) } }

    val explained: List<CompatProblem> by lazy { CompatCatalog.FEATURES.mapNotNull { ProblemText.of(it, results) } }

    fun toText(): String = buildString {
        fun row(vararg v: String) = append(v.joinToString("\t") { it.replace(Regex("[\\t\\r\\n]+"), " ") }).append('\n')
        row("key", firmware.key)
        row("fingerprint", firmware.fingerprint)
        row("app", app)
        firmware.packages.toSortedMap().forEach { (p, v) -> row("pkg", p, v) }
        row("probed", probedAt.toString(), propCount.toString())
        if (error.isNotEmpty()) row("error", error)
        problems.forEach { row("problem", it) }
        CompatCatalog.SIGNALS.forEach { n -> states[n.id]?.let { (s, d) -> row("sig", n.id, s.name, n.title, d) } }
    }

    companion object {
        /** null — файла нет, он повреждён или записан другой ревизией правил (ключ не сходится). */
        fun parse(text: String): CompatProfile? {
            var key = ""
            var fp: String? = null
            var app = ""
            var probed = 0L
            var count = 0
            var error = ""
            val pk = LinkedHashMap<String, String>()
            val st = LinkedHashMap<String, Pair<SignalState, String>>()
            text.lineSequence().forEach { line ->
                val c = line.split('\t')
                fun at(i: Int) = c.getOrElse(i) { "" }
                when (c[0]) {
                    "key" -> key = at(1)
                    "fingerprint" -> fp = at(1)
                    "app" -> app = at(1)
                    "pkg" -> pk[at(1)] = at(2)
                    "probed" -> { probed = at(1).toLongOrNull() ?: 0L; count = at(2).toIntOrNull() ?: 0 }
                    "error" -> error = at(1)
                    "sig" -> SignalState.values().firstOrNull { it.name == at(2) }?.let { st[at(1)] = it to at(4) }
                }
            }
            val fw = Firmware(fp ?: return null, pk)
            // Другая ревизия: прошивку для сравнения отдаём, результаты — нет.
            return if (key == fw.key) CompatProfile(fw, app, probed, count, error, st) else CompatProfile(fw, app)
        }
    }
}

/** Таблица «ID → имя» прошивки и список свойств: компактный текст для пакета логов. */
object PropTables {
    fun names(m: Map<String, String>): String = m.toSortedMap().entries.joinToString("\n", postfix = "\n") { "${it.key} ${it.value}" }

    fun parseNames(text: String): Map<String, String> = text.lineSequence().mapNotNull { l ->
        l.trim().split(' ').takeIf { it.size == 2 && it[0].startsWith("0x") }?.let { it[0] to it[1] }
    }.toMap()

    /** `214028c2:1` по 12 в строке: ~1300 свойств — около 15 КБ. */
    fun props(access: Map<String, Int>): String = access.toSortedMap().entries
        .map { "${it.key.removePrefix("0x")}:${it.value}" }.chunked(12).joinToString("\n", postfix = "\n") { it.joinToString(" ") }

    fun parseProps(text: String): Map<String, Int> = text.split(' ', '\n').mapNotNull { t ->
        val (id, a) = t.trim().split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
        a.toIntOrNull()?.let { "0x$id" to it }
    }.toMap()

    /** Разделитель синонимов: у одного ID в таблице бывает несколько имён. */
    const val ALIAS = '|'

    fun aliases(name: String): List<String> = name.split(ALIAS)

    /** Имя → ID, каждый синоним отдельно. */
    fun ids(names: Map<String, String>): Map<String, String> =
        names.entries.flatMap { e -> aliases(e.value).map { it to e.key } }.toMap()

    /** «ИМЯ = новый ID», если ни одно имя [known] больше не указывает на [id], а хоть одно — на другой. */
    fun movedTo(id: String, known: String?, ids: Map<String, String>): String? {
        val now = aliases(known ?: return null).mapNotNull { n -> ids[n]?.let { n to it } }
        return now.firstOrNull()?.takeIf { now.none { it.second == id } }?.let { "${it.first} = ${it.second}" }
    }

    /** Группы, где бывают нужные нам величины. Прочее (связь, навигация, учётные данные) в пакет не идёт. */
    private val VALUE_GROUPS = Regex("^(AC|BCM|BMS|CS|DSM|EMS|EPB|ESP|GCU|IC|LRSM|MCUF0|MCUR0|OBC|PLG|SRR|SWHC|VCU|WARN|SPEED|FUEL|MRR|MPC|MDC|RCW|RCTA|BSD|LAMP)_.*")

    /** Вне групп: режим руля нужен обучению, остальной `EPS_` — нет. */
    private const val EPS_MODE = "EPS_MODESTATUS"

    /** Из предупреждений, рычагов и радаров не берём ключи, телефон, блок параметров неизвестного содержания; VIN — ниоткуда. */
    private val PRIVATE = Regex("^(CS|PLG|SRR|WARN)_.*(KEY|PHONE|PARA$).*|(^|.*_)VIN(_.*|$)")

    /** Можно ли показать значение свойства [name] в пакете логов. */
    fun valueAllowed(name: String?): Boolean = name != null &&
        (name in com.evolute.evodeck.core.avas.AvasStatus.NAMES || name == EPS_MODE || aliases(name).any(VALUE_GROUPS::matches)) &&
        aliases(name).none(PRIVATE::matches)

    /** `ID ИМЯ доступ значение` — числовой снимок для поиска сигналов по пакету логов. */
    fun values(d: PropDump, names: Map<String, String>): String = d.all.toSortedMap().entries.mapNotNull { (id, v) ->
        val n = names[id]?.takeIf(::valueAllowed) ?: return@mapNotNull null
        "$id $n ${d.access[id] ?: 0} ${com.evolute.evodeck.core.adas.AdasPps.canRaw(v) ?: RpmCapture.fmt(v)}"
    }.joinToString("\n", postfix = "\n")

    /** Имена, которые в новой прошивке получили другой ID: «ИМЯ старый → новый». */
    fun moved(old: Map<String, String>, now: Map<String, String>): List<String> {
        val ids = ids(now)
        return old.entries.sortedBy { it.key }.mapNotNull { (id, n) -> movedTo(id, n, ids)?.replace(" = ", " $id → ") }
    }
}
