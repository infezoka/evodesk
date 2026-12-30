package com.evolute.evodeck.core.climate

import com.evolute.evodeck.core.ShellResult

/**
 * Подтверждение владельцем управления климатом из UI (вместо ручного adb shell).
 * Файл-источник истины — [ClimateRuntime.CONFIRM_FILE]; пишется через локальный
 * ADB (uid shell: /data/local/tmp принадлежит shell). Здесь — чистая логика
 * (команды, разбор ответа, состояние для UI), тестируется на JVM.
 */
object ClimateOwnerConfirm {

    /** Флаг в prefs: UI помнит, что владелец разрешал. Истина — содержимое файла. */
    const val PREFS = "evodeck_climate"
    const val PREF_CONFIRMED = "climate_owner_confirmed"

    /**
     * Токены, которые пишутся в файл: все элементы, у которых есть команда F515.
     * HEAT не попадает — у него нет ключа адаптера.
     */
    val TOKENS: List<String> = ClimateControl.entries.filter { it.adapterKey != null }.map { it.id }

    val EXPECTED: Set<ClimateControl> = ClimateControl.entries.filter { it.adapterKey != null }.toSet()

    /** Полный набор до 1.50 (6 токенов): его писала кнопка «Разрешить» старых версий. */
    val LEGACY: Set<ClimateControl> = setOf(
        ClimateControl.TEMP, ClimateControl.FAN, ClimateControl.AUTO,
        ClimateControl.AC, ClimateControl.AIRFLOW, ClimateControl.DEFROST
    )

    /**
     * Дописывать ли новые токены автоматически: только если в файле весь старый
     * полный набор (владелец разрешал «всё» старой кнопкой), а нового нет. Ручной
     * частичный набор (например `temp fan`) не расширяем — это решение владельца.
     */
    fun needsMigration(fileSet: Set<ClimateControl>, ownerPref: Boolean): Boolean =
        ownerPref && fileSet.containsAll(LEGACY) && !fileSet.containsAll(EXPECTED)

    /** Предупреждение для диалога. */
    const val WARNING =
        "Команды климата идут через вендорский адаптер напрямую и не проверены производителем " +
            "для такого использования. Включаете на риск. Команда уходит только при свежих " +
            "данных климата и не чаще раза в 0,4 с. Подогрев (PTC) останется недоступен: " +
            "для F515 нет подтверждённого ключа ID_HVAC_HEAT_*."

    private fun dir(file: String) = file.substringBeforeLast('/')

    /** Одна строка shell: каталог, запись токенов, права, контрольное чтение. */
    fun grantCommand(file: String = ClimateRuntime.CONFIRM_FILE): String =
        "mkdir -p ${dir(file)} && echo '${TOKENS.joinToString(" ")}' > $file && chmod 666 $file && cat $file"

    /** Удаление и проверка, что файла нет. */
    fun revokeCommand(file: String = ClimateRuntime.CONFIRM_FILE): String =
        "rm -f $file; if [ -e $file ]; then echo STILL_EXISTS; else echo REVOKED; fi"

    private const val READ_OK = "EVO_READ_OK"
    private const val READ_NONE = "EVO_READ_NONE"

    /**
     * Чтение с явным итогом. Голый `cat 2>/dev/null` отвечал пустой строкой и когда файла нет, и когда
     * его не удалось прочитать, — второе сбрасывало разрешение.
     */
    fun readCommand(file: String = ClimateRuntime.CONFIRM_FILE): String =
        "if [ -e $file ]; then cat $file && echo && echo $READ_OK; else echo $READ_NONE; fi"

    /** Содержимое файла; "" — файла нет; null — прочитать не удалось (в т.ч. обрезанный ответ). */
    fun parseRead(r: ShellResult): String? {
        val lines = r.output.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return when (lines.lastOrNull()) {
            READ_NONE -> ""
            READ_OK -> lines.dropLast(1).joinToString("\n")
            else -> null
        }
    }

    /** Для журнала: от кого работает adbd и чьи каталог с файлом. Ничего не меняет. */
    fun rightsCommand(file: String = ClimateRuntime.CONFIRM_FILE): String =
        "id -u; cat /proc/self/attr/current; echo; ls -ldZ ${dir(file)} $file 2>&1"

    fun rightsLine(r: ShellResult): String =
        r.output.replace('\u0000', ' ').lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" | ").take(400)

    sealed class Result {
        data class Ok(val confirmed: Set<ClimateControl>) : Result()
        data class Failed(val reason: String) : Result()
    }

    /** Разбор ответа записи: файл должен читаться обратно с полным набором токенов. */
    fun parseGrant(r: ShellResult): Result {
        val set = ClimatePolicy.parseConfirmed(r.output)
        return when {
            r.exitCode != 0 -> Result.Failed("запись не удалась (код ${r.exitCode}): ${r.output.trim().take(120)}")
            set != EXPECTED -> Result.Failed("файл прочитан не полностью: ${r.output.trim().take(120)}")
            else -> Result.Ok(set)
        }
    }

    fun parseRevoke(r: ShellResult): Result = when {
        r.output.contains("REVOKED") -> Result.Ok(emptySet())
        r.output.contains("STILL_EXISTS") -> Result.Failed("файл не удалён (нет прав?)")
        else -> Result.Failed("нет ответа: ${r.output.trim().take(120)}")
    }

    /**
     * Выполнить команду через [run] (подключение ADB + shell). Любое исключение —
     * «ADB недоступен», без падения.
     */
    fun execute(
        run: (String) -> ShellResult,
        grant: Boolean,
        attempts: Int = 1,
        pause: (Long) -> Unit = {}
    ): Result {
        val cmd = if (grant) grantCommand() else revokeCommand()
        var last: Throwable? = null
        val n = attempts.coerceAtLeast(1)
        for (i in 0 until n) {
            if (i > 0) pause(RETRY_PAUSE_MS)
            val r = try {
                run(cmd)
            } catch (e: Throwable) {
                // Обрыв сессии (adbd перезапускает ensureRoot демона климата/EvoCar) —
                // повторяем; ответ shell (Permission denied и т.п.) не повторяем.
                last = e
                continue
            }
            return if (grant) parseGrant(r) else parseRevoke(r)
        }
        val e = last
        return Result.Failed("локальный ADB недоступен: ${e?.message ?: e?.javaClass?.simpleName ?: "?"}")
    }

    /** Пауза между попытками записи при обрыве ADB (перезапуск adbd длится ~1–3 с). */
    const val RETRY_PAUSE_MS = 1_500L

    /** Попыток записи/удаления файла из UI. */
    const val UI_ATTEMPTS = 3

    /**
     * Новое значение подтверждений после чтения файла. [text] == null — чтение не удалось
     * (ADB недоступен/перезапуск adbd): оставляем [current], иначе временный сбой ADB
     * сбрасывал разрешение в «ничего», и карточка оставалась серой до перезапуска.
     * Пустая строка — файла нет ([parseRead]), это честное «не разрешено».
     */
    fun afterRead(current: Set<ClimateControl>, text: String?): Set<ClimateControl> =
        if (text == null) current else ClimatePolicy.parseConfirmed(text)

    /** Подтверждения сразу после успешной записи/удаления (не ждём повторного чтения). */
    fun afterWrite(current: Set<ClimateControl>, grant: Boolean, r: Result): Set<ClimateControl> = when (r) {
        is Result.Ok -> if (grant) r.confirmed else emptySet()
        is Result.Failed -> current
    }

    /** Пояснение в окне разрешения, пока запись закрыта предохранителем; null — открыта. */
    fun gateNote(gate: ClimateGate): String? = gate.label?.let {
        "Команды закрыты не здесь: $it. Разрешение сохранится, но само их не откроет. " +
            if (gate.learned.isEmpty()) "Сначала нужна команда, проверенная на этой машине: «Обучение действиям» → «Проверить команду»."
            else "Работают проверенные на этой машине: " + gate.learned.joinToString { c -> c.label } + "."
    }

    /** Что ответить на удачное «Разрешить»: обещаем только то, что действительно заработает. */
    fun grantedText(gate: ClimateGate): String =
        if (gate.anyOpen) "Управление климатом разрешено" else "Разрешение сохранено, но ${gate.label}"

    /** Состояние для UI: файл — истина, флаг prefs только помогает объяснить расхождение. */
    enum class UiState(val label: String) {
        CONFIRMED("управление разрешено"),
        PARTIAL("разрешено частично (файл правили вручную)"),
        NOT_CONFIRMED("управление не разрешено"),
        /** Файл ещё не прочитан: это не отказ и не пропажа. */
        UNREAD("разрешение ещё не прочитано: жду локальный ADB"),
        LOST("разрешение пропало (файл удалён) — разрешите снова")
    }

    /** [read] — файл хоть раз прочитан (или записан) в этом процессе. */
    fun uiState(fileSet: Set<ClimateControl>, prefConfirmed: Boolean, read: Boolean = true): UiState = when {
        fileSet.containsAll(EXPECTED) -> UiState.CONFIRMED
        fileSet.isNotEmpty() -> UiState.PARTIAL
        !read -> UiState.UNREAD
        prefConfirmed -> UiState.LOST
        else -> UiState.NOT_CONFIRMED
    }
}
