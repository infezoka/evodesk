package com.evolute.evodeck.core.learn

import com.evolute.evodeck.core.compat.CompatStore
import com.evolute.evodeck.core.compat.Firmware
import com.evolute.evodeck.core.compat.PropTables
import com.evolute.evodeck.core.compat.ReferenceNames
import com.evolute.evodeck.scenario.MiniJson
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs

/**
 * Код прошивки для обмена между машинами: сборка и версии пакетов, без правил проверки
 * ([Firmware.key] меняется и от них). Так же его считает сервер (`logsrv/app/learned.py`).
 */
fun Firmware.shareId(): String =
    MessageDigest.getInstance("SHA-256")
        .digest(("$fingerprint|" + packages.toSortedMap().entries.joinToString("|") { "${it.key}=${it.value}" }).toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }

/**
 * Чем это действие, возможно, включается. Только запись для разработчика: команд по этим данным
 * EvoDeck не шлёт, даже если [confirmed]; действующие команды по-прежнему проверяет WriteGate.
 */
data class WriteCandidate(
    val kind: String,
    /** Номер в этой прошивке или ключ адаптера. */
    val key: String,
    val name: String? = null,
    val referenceId: String? = null,
    val access: Int? = null,
    /** Свойство команды изменилось вместе с действием. */
    val observed: Boolean = false,
    /** Раскладка номеров проверена (WriteGate открыт) и номер тот же, что в проверенной прошивке. */
    val confirmed: Boolean = false
) {
    companion object {
        const val PROPERTY = "car-property"
        const val ADAPTER = "adapter"

        /**
         * null — номера команды в этой прошивке не знаем. [gate] — ответ `WriteGate.refusal()`: null — открыт.
         * Без таблицы имён и подтверждённой раскладки прежний номер не предлагаем: он может быть чужим.
         */
        fun of(action: LearnAction, names: Map<String, String>, access: Map<String, Int>, changed: Set<String>, gate: String?): WriteCandidate? {
            action.adapterKey?.let { return WriteCandidate(ADAPTER, it) }
            val ref = action.writeId ?: return null
            val now = LearnNames.resolve(ref, names) ?: ref.takeIf { names.isEmpty() && gate == null } ?: return null
            val acc = access[now]
            return WriteCandidate(
                PROPERTY, now, names[now] ?: action.writeName, ref, acc, now in changed,
                confirmed = gate == null && now == ref && (acc == null || acc and 2 != 0)
            )
        }
    }
}

/** Положение функции и значение сигнала в нём. */
data class LearnPosition(val label: String, val value: Double)

/** Другой сигнал, который менялся и возвращался вместе с функцией: среди них бывает и команда. */
data class RelatedSignal(val key: String, val name: String?, val access: Int?)

/** Подтверждённая человеком привязка: действие → сигнал состояния в этой прошивке. */
data class LearnedBinding(
    val action: String,
    val title: String,
    val readKey: String,
    val readName: String?,
    val referenceId: String?,
    val before: Double,
    val positions: List<LearnPosition>,
    val off: Double?,
    val evidence: Evidence,
    val changedAtMs: Long,
    val confirmedAtMs: Long,
    /** Когда пройдена повторная проверка ([LearnVerify]); 0 — ещё нет, на чтение привязка не влияет. */
    val verifiedAtMs: Long,
    val app: String,
    val write: WriteCandidate? = null,
    val related: List<RelatedSignal> = emptyList(),
    /** Свойства-команды, которые менялись вместе с функцией ([WriteRules.observe]); из них человек выбирает. */
    val observed: List<ObservedCommand> = emptyList(),
    /** Команда, проверенная записью на этой машине. На чтение не влияет; права даёт [DynamicWritePolicy.use]. */
    val command: LearnedCommand? = null
) {
    val verified: Boolean get() = verifiedAtMs > 0L

    /** Для чужих машин: команды проверены только здесь. */
    fun withoutCommand(): LearnedBinding = if (command == null && observed.isEmpty()) this else copy(observed = emptyList(), command = null)

    companion object {
        private const val MAX_RELATED = 10

        fun of(a: LearnAction, c: LearnCandidate, labels: List<String>, all: List<LearnCandidate>, write: WriteCandidate?, app: String, now: Long,
            observed: List<ObservedCommand> = emptyList()) =
            LearnedBinding(
                a.id, a.title, c.key, c.name, a.readId, c.before,
                c.on.mapIndexed { i, v -> LearnPosition(labels.getOrNull(i) ?: a.label(i), v) },
                c.off, c.evidence, c.changedAtMs, now, 0L, app, write,
                all.filter { it !== c && it.evidence == Evidence.TOGGLED && it.otherAction == null }
                    .take(MAX_RELATED).map { RelatedSignal(it.key, it.name, it.access) },
                observed
            )
    }
}

/**
 * Повторная проверка сохранённой привязки: человек заново проходит положения, а сигнал читается напрямую.
 * Случайное совпадение при обучении здесь не повторится.
 */
class LearnVerify(val binding: LearnedBinding) {
    data class Step(val label: String, val value: Double, val back: Boolean)

    val steps: List<Step> = binding.positions.map { Step(it.label, it.value, false) } + Step("исходное", binding.before, true)

    var index = 0
        private set
    val current: Step? get() = steps.getOrNull(index)

    /** true — значение то, которое ждали; переходим к следующему шагу. Иначе шаг можно повторить. */
    fun feed(value: Double?): Boolean {
        val s = current ?: return false
        if (value == null || abs(value - s.value) > TOLERANCE) return false
        index++
        return true
    }

    /** Все шаги пройдены: возврат тоже увидели, поэтому и основание полное. */
    fun result(now: Long): LearnedBinding? =
        if (current != null) null else binding.copy(verifiedAtMs = now, evidence = Evidence.TOGGLED)

    private companion object {
        /** Уставка приходит как float. */
        const val TOLERANCE = 0.05
    }
}

/** Файл `learned-actions-<ключ>.json`: привязки одной прошивки. */
data class LearnedBook(
    val firmware: Firmware,
    val updatedAtMs: Long,
    val bindings: Map<String, LearnedBinding>,
    /** Действия, которых в этой машине нет: при обходе не предлагаются. */
    val absent: Set<String> = emptySet()
) {
    fun toJson(): String {
        val head = linkedMapOf<String, Any?>(
            "format" to FORMAT, "version" to VERSION, "firmwareId" to firmware.shareId(),
            "profileKey" to firmware.key, "fingerprint" to firmware.fingerprint,
            "packageVersions" to firmware.packages.toSortedMap(), "updatedAt" to updatedAtMs, "absent" to absent.sorted()
        ).entries.joinToString(",\n") { "  ${MiniJson.write(it.key)}: ${MiniJson.write(it.value)}" }
        val rows = bindings.toSortedMap().values.joinToString(",\n") { "    ${MiniJson.write(it.action)}: ${MiniJson.write(encode(it))}" }
        return "{\n$head,\n  \"actions\": {" + (if (rows.isEmpty()) "" else "\n$rows\n  ") + "}\n}\n"
    }

    companion object {
        const val FORMAT = "evodeck-learned-actions"
        const val VERSION = 1
        const val MAX_CHARS = 256 * 1024

        private fun encode(b: LearnedBinding): Map<String, Any?> = linkedMapOf(
            "title" to b.title,
            "read" to linkedMapOf(
                "id" to b.readKey, "name" to b.readName, "type" to PropId.type(b.readKey), "referenceId" to b.referenceId
            ),
            "values" to linkedMapOf(
                "before" to b.before, "positions" to b.positions.map { linkedMapOf("label" to it.label, "value" to it.value) }, "off" to b.off
            ),
            "evidence" to b.evidence.name, "changedAt" to b.changedAtMs, "confirmedAt" to b.confirmedAtMs,
            "verifiedAt" to b.verifiedAtMs, "app" to b.app,
            "writeCandidate" to b.write?.let {
                linkedMapOf(
                    "kind" to it.kind, "key" to it.key, "name" to it.name, "referenceId" to it.referenceId,
                    "access" to it.access, "observed" to it.observed, "confirmed" to it.confirmed
                )
            },
            "related" to b.related.map { linkedMapOf("id" to it.key, "name" to it.name, "access" to it.access) }
        ).also { m ->
            // Нет команд — файл точно такой, как в прежних версиях.
            if (b.observed.isNotEmpty()) m["observedCommands"] = b.observed.map { linkedMapOf("id" to it.key, "name" to it.name) }
            b.command?.let {
                m["write"] = linkedMapOf<String, Any?>(
                    "id" to it.key, "name" to it.name, "type" to it.type, "access" to it.access, "values" to linkedMapOf("on" to it.steps.last().send, "off" to it.back.send),
                    "readId" to it.readKey, "fromTable" to it.fromTable, "device" to it.device, "writeVerifiedAt" to it.writeVerifiedAtMs, "app" to it.app
                ).also { w ->
                    // Простая команда «включить/выключить» записана ровно как раньше.
                    if (it.steps.size > 1) w["steps"] = it.steps.map { s -> linkedMapOf("label" to s.label, "send" to s.send, "read" to s.read) }
                    if (it.down != null) w["down"] = it.down
                }
            }
        }

        /**
         * null — команды нет или она записана не полностью: тогда остаётся одно чтение. Положений в файле нет — это простая
         * команда прежних версий: значения чтения берём из самой привязки ([positions], [before]).
         */
        private fun command(m: Map<*, *>?, positions: List<LearnPosition>, before: Double): LearnedCommand? = m?.let {
            runCatching {
                val v = it["values"] as Map<*, *>
                LearnedCommand(
                    (it["id"] as String).lowercase(), it["name"] as String, it["type"] as String, int(it["access"])!!,
                    (it["steps"] as? List<*>)?.map { s -> (s as Map<*, *>).let { p -> CommandStep(p["label"] as String, p["send"] as Double, p["read"] as Double) } }
                        ?: positions.single().let { p -> listOf(CommandStep(p.label, v["on"] as Double, p.value)) },
                    CommandStep(WriteRules.BACK, v["off"] as Double, before),
                    (it["readId"] as String).lowercase(), it["fromTable"] == true, it["device"] as String, long(it["writeVerifiedAt"]), it["app"] as? String ?: "",
                    (it["down"] as? String)?.lowercase()
                ).takeIf { c -> PropId.valid(c.key) && c.steps.isNotEmpty() && (c.down == null || PropId.valid(c.down)) }
            }.getOrNull()
        }

        private fun int(v: Any?): Int? = (v as? Double)?.takeIf { it == Math.rint(it) }?.toInt()

        /** null — не наш формат, другая версия или файл повреждён. Одна негодная привязка остальных не отнимает. */
        fun parse(text: String): LearnedBook? = runCatching {
            if (text.length > MAX_CHARS) return null
            val m = MiniJson.parse(text) as? Map<*, *> ?: return null
            if (m["format"] != FORMAT || (m["version"] as? Double) != VERSION.toDouble()) return null
            val fp = (m["fingerprint"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            val packages = (m["packageVersions"] as? Map<*, *> ?: return null).entries
                .associate { (it.key as String) to (it.value as? String ?: return null) }
            val rows = (m["actions"] as? Map<*, *>).orEmpty().entries.mapNotNull { (k, v) ->
                runCatching { decode(k as String, v as Map<*, *>) }.getOrNull()
            }
            val absent = (m["absent"] as? List<*>).orEmpty().filterIsInstance<String>().toSet()
            LearnedBook(Firmware(fp, packages), long(m["updatedAt"]), rows.associateBy { it.action }, absent)
        }.getOrNull()

        private fun long(v: Any?): Long = (v as? Double)?.toLong() ?: 0L

        private fun decode(action: String, m: Map<*, *>): LearnedBinding? {
            val read = m["read"] as Map<*, *>
            val values = m["values"] as Map<*, *>
            val key = (read["id"] as String).lowercase()
            if (!PropId.valid(key)) return null
            val positions = (values["positions"] as List<*>).map { p ->
                p as Map<*, *>
                LearnPosition(p["label"] as String, p["value"] as Double)
            }
            if (positions.isEmpty()) return null
            val w = m["writeCandidate"] as? Map<*, *>
            return LearnedBinding(
                action, m["title"] as? String ?: action, key, read["name"] as? String, read["referenceId"] as? String,
                values["before"] as Double, positions, values["off"] as? Double,
                Evidence.valueOf(m["evidence"] as String), long(m["changedAt"]), long(m["confirmedAt"]), long(m["verifiedAt"]),
                m["app"] as? String ?: "",
                w?.let {
                    WriteCandidate(
                        it["kind"] as String, it["key"] as String, it["name"] as? String, it["referenceId"] as? String,
                        (it["access"] as? Double)?.toInt(), it["observed"] == true, it["confirmed"] == true
                    )
                },
                (m["related"] as? List<*>).orEmpty().map { r ->
                    r as Map<*, *>
                    RelatedSignal(r["id"] as String, r["name"] as? String, (r["access"] as? Double)?.toInt())
                },
                (m["observedCommands"] as? List<*>).orEmpty().mapNotNull { o ->
                    (o as? Map<*, *>)?.let { ObservedCommand((it["id"] as? String ?: return@mapNotNull null).lowercase(), it["name"] as? String ?: return@mapNotNull null) }
                        ?.takeIf { c -> PropId.valid(c.key) }
                },
                command(m["write"] as? Map<*, *>, positions, values["before"] as Double)
            )
        }
    }
}

/**
 * Как привязка влияет на EvoDeck: только на чтение и только там, где таблица имён прошивки ответа не дала.
 * Нашла таблица сигнал по имени — верим ей, привязка остаётся записью наблюдения.
 */
object LearnedReads {
    /** Наш номер → номер в машине. */
    fun overrides(bindings: Collection<LearnedBinding>, names: Map<String, String>): Map<String, String> {
        val ids = PropTables.ids(names)
        val out = LinkedHashMap<String, String>()
        for (b in bindings) {
            val ref = LearnCatalog.byId(b.action)?.readId ?: continue
            if (!b.verified || b.evidence != Evidence.TOGGLED || !PropId.valid(b.readKey) || '@' in b.readKey) continue
            if (!PropId.sameType(ref, b.readKey)) continue
            if (PropTables.aliases(ReferenceNames.NAMES[ref] ?: continue).any { it in ids }) continue
            // По таблице это другой наш сигнал: человек выбрал не ту строку.
            if (names[b.readKey]?.let { n -> PropTables.aliases(n).any { it in OURS } } == true) continue
            out[ref] = b.readKey
        }
        // Один номер на два действия: какое из них верно, неизвестно.
        val twice = out.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        return out.filterValues { it !in twice }
    }

    private val OURS: Set<String> by lazy { ReferenceNames.NAMES.values.flatMap(PropTables::aliases).toSet() }
}

/**
 * Привязки в `files/`. Подходят только при той же сборке и тех же версиях пакетов ([Firmware]): ключ в имени
 * файла меняется и от правил проверки, поэтому сверяются сами данные, а не имя.
 */
class LearnedStore(private val dir: File) {

    private fun local(): List<File> =
        dir.listFiles { f -> f.isFile && f.name.startsWith(PREFIX) && f.name.endsWith(".json") }?.sortedBy { it.name }.orEmpty()

    private fun read(f: File): LearnedBook? =
        runCatching { if (f.length() > LearnedBook.MAX_CHARS * 2L) null else LearnedBook.parse(f.readText()) }.getOrNull()

    /** Всё, что записано на этой машине для [fw]. */
    fun book(fw: Firmware): LearnedBook {
        val books = local().mapNotNull(::read).filter { it.firmware == fw }.sortedBy { it.updatedAtMs }
        return LearnedBook(fw, books.lastOrNull()?.updatedAtMs ?: 0L, newest(books), books.lastOrNull()?.absent.orEmpty())
    }

    /** Выучено на этой машине. */
    fun own(fw: Firmware): Map<String, LearnedBinding> = book(fw).bindings

    /** Пришло со сборкой EvoDeck или с сервера; без проверки не принимаем. */
    fun shared(fw: Firmware): Map<String, LearnedBinding> = SHARED
        .mapNotNull { read(File(dir, it)) }.filter { it.firmware == fw }
        // Команду чужая машина за нас не проверяла, даже если файл попал сюда в обход [installShared].
        .fold(emptyMap()) { all, b -> all + b.bindings.filterValues { it.verified }.mapValues { it.value.withoutCommand() } }

    /** Действует сейчас: своё важнее пришедшего. */
    fun active(fw: Firmware): Map<String, LearnedBinding> = shared(fw) + own(fw).filterValues { it.verified }

    fun save(fw: Firmware, b: LearnedBinding, now: Long): File {
        val old = book(fw)
        return write(old.copy(updatedAtMs = now, bindings = old.bindings + (b.action to b), absent = old.absent - b.action))
    }

    /** Забыть своё; общая привязка, если она есть, снова начнёт действовать. */
    fun remove(fw: Firmware, action: String, now: Long) {
        val old = book(fw)
        write(old.copy(updatedAtMs = now, bindings = old.bindings - action))
    }

    /** Отметить, что функции в машине нет (или снять отметку). */
    fun setAbsent(fw: Firmware, action: String, absent: Boolean, now: Long) {
        val old = book(fw)
        write(old.copy(updatedAtMs = now, absent = if (absent) old.absent + action else old.absent - action))
    }

    private fun write(b: LearnedBook): File {
        val f = File(dir, fileName(b.firmware))
        val old = local().filter { it != f && read(it)?.firmware == b.firmware }
        if (b.bindings.isEmpty() && b.absent.isEmpty()) f.delete() else put(f, b.toJson())
        // Та же прошивка под прежним ключом: иначе удалённая привязка вернулась бы из старого файла.
        old.forEach { it.delete() }
        return f
    }

    /**
     * Общие файлы ([texts]) → один [name] для этой прошивки: его читает и процесс приборки, которому assets и
     * сеть ни к чему. Чужая прошивка и непроверенное отбрасываются. Возвращает число привязок.
     */
    fun installShared(name: String, fw: Firmware, texts: List<String>): Int {
        require(name in SHARED)
        val f = File(dir, name)
        val books = texts.mapNotNull(LearnedBook::parse).filter { it.firmware == fw }
        val all = newest(books).filterValues { it.verified }.mapValues { it.value.withoutCommand() }
        if (all.isEmpty()) {
            f.delete()
            return 0
        }
        val text = LearnedBook(fw, books.maxOf { it.updatedAtMs }, all).toJson()
        if (runCatching { f.readText() }.getOrNull() != text) put(f, text)
        return all.size
    }

    /** Поправка к чтению для [names]; прошивка — из сохранённого профиля. */
    fun reads(names: Map<String, String>): Map<String, String> {
        if (local().isEmpty() && SHARED.none { File(dir, it).isFile }) return emptyMap()
        val fw = CompatStore(dir).profile()?.firmware ?: return emptyMap()
        return LearnedReads.overrides(active(fw).values, names)
    }

    fun saveSession(text: String) {
        // Обход — это десятки сеансов: держим последние, а не только один.
        val f = File(dir, SESSION)
        val old = runCatching { f.readText() }.getOrDefault("")
        put(f, (old + text + "\n").takeLast(MAX_SESSION))
    }

    private fun put(f: File, text: String) {
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.writeText(text)
            tmp.delete()
        }
    }

    companion object {
        const val PREFIX = "learned-actions-"
        const val BUNDLED = "learned-bundled.json"
        const val SERVER = "learned-server.json"
        const val SESSION = "learned-session.txt"
        private const val MAX_SESSION = 300_000
        /** По возрастанию важности: ответ сервера свежее вложенного в сборку. */
        private val SHARED = listOf(BUNDLED, SERVER)
        /** Каталог в assets с проверенными файлами `learned-actions-*.json`. */
        const val ASSETS = "learned"

        fun fileName(fw: Firmware): String = "$PREFIX${fw.key}.json"

        private fun newest(books: List<LearnedBook>): Map<String, LearnedBinding> =
            books.flatMap { it.bindings.values }.sortedBy { it.confirmedAtMs }.associateBy { it.action }
    }
}
