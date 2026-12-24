package com.evolute.evodeck.core.maps

import android.content.Context
import com.evolute.evodeck.core.Adb
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.fullscreen.BarHide

/**
 * Чистая логика «Полного экрана»: разбор и сборка `settings global policy_control`
 * без Android и без shell — поэтому покрыта unit-тестами
 * (`MapsFullscreenTest`).
 *
 * Формат AOSP 11 (`frameworks/base/.../policy/PolicyControl`) — **пары через двоеточие**,
 * а запятая разделяет **список пакетов внутри одной пары**:
 *
 * ```
 * immersive.status=apps:immersive.full=com.a,com.b
 * ```
 *
 * Имена пар: `immersive.full` (скрыть и статус-бар, и панель навигации),
 * `immersive.status`, `immersive.navigation`; значение — список пакетов или `*`
 * (все приложения). Важен только `immersive.full`: пакет EvoDeck **добавляем**
 * к списку, чужие пары и чужие пакеты сохраняем и возвращаем при выключении.
 */
object MapsFullscreen {

    const val SETTING = "policy_control"
    const val IMMERSIVE = "immersive.full"
    const val CONFIRMATIONS = "immersive_mode_confirmations"

    /** Значение «все приложения»: полный экран уже есть у любого пакета. */
    const val WILDCARD = "*"

    private const val ENTRY_SEPARATOR = ':'
    private const val LIST_SEPARATOR = ','

    /**
     * Одна пара настройки. [name] == null — фрагмент без `=`, который мы не понимаем;
     * такой фрагмент возвращаем байт-в-байт, чтобы не потерять чужое значение.
     */
    data class Entry(val name: String?, val value: String) {
        fun render(): String = if (name == null) value else "$name=$value"
    }

    /** `null`, `null`-строка и пустое значение означают «настройки нет». */
    fun value(raw: String?): String {
        val v = raw?.trim().orEmpty()
        return if (v == "null" || v == "!null") "" else v
    }

    /** Разбор строки настройки на пары; пустые фрагменты отбрасываются. */
    fun parse(raw: String?): List<Entry> = value(raw)
        .split(ENTRY_SEPARATOR)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { segment ->
            val i = segment.indexOf('=')
            if (i <= 0) Entry(null, segment)
            else Entry(segment.substring(0, i).trim(), segment.substring(i + 1).trim())
        }

    /** Сборка значения настройки: пары через `:`, пустые не пишем. */
    fun render(entries: List<Entry>): String =
        entries.map { it.render() }.filter { it.isNotEmpty() }.joinToString(ENTRY_SEPARATOR.toString())

    /** Пакеты одной пары: запятая — разделитель списка внутри пары. */
    fun packages(entry: Entry): List<String> =
        entry.value.split(LIST_SEPARATOR).map { it.trim() }.filter { it.isNotEmpty() }

    private fun isFull(entry: Entry): Boolean =
        entry.name?.equals(IMMERSIVE, ignoreCase = true) == true

    /** Пары, кроме `immersive.full` — их мы не трогаем и проверяем после записи. */
    fun foreign(raw: String?): List<String> =
        parse(raw).filterNot { isFull(it) }.map { it.render() }

    /** Все пакеты всех `immersive.full` (включая `*`), без повторов. */
    fun fullPackages(raw: String?): List<String> =
        parse(raw).filter { isFull(it) }.flatMap { packages(it) }.distinct()

    fun hasFullscreen(raw: String?, pkg: String): Boolean =
        fullPackages(raw).any { it == WILDCARD || it == pkg }

    /**
     * Включает: добавляет [pkg] к существующему `immersive.full` (список пакетов
     * не перезаписывается!) или создаёт пару, если её не было. `*` уже покрывает
     * пакет EvoDeck — значение не меняем.
     */
    fun enable(current: String?, pkg: String): String {
        if (pkg.isBlank()) return value(current)
        val all = parse(current).toMutableList()
        if (hasFullscreen(current, pkg)) return render(all)
        val fullIndex = all.indexOfFirst { isFull(it) }
        if (fullIndex < 0) {
            all += Entry(IMMERSIVE, pkg)
        } else {
            val name = all[fullIndex].name ?: IMMERSIVE
            val pkgs = packages(all[fullIndex]) + pkg
            all[fullIndex] = Entry(name, pkgs.joinToString(LIST_SEPARATOR.toString()))
        }
        return render(all)
    }

    /**
     * Выключает: убирает [pkg] из всех `immersive.full`, сохраняя остальные пакеты и
     * чужие пары. Если после этого `immersive.full` не осталось, возвращает те, что
     * были до включения ([original]); чужие `immersive.full`, добавленные позже, не
     * трогаются. Если пакета EvoDeck нет — значение не меняется.
     */
    fun disable(current: String?, pkg: String, original: String?): String {
        val all = parse(current)
        if (all.none { isFull(it) && packages(it).contains(pkg) }) return render(all)
        val kept = ArrayList<Entry>()
        for (entry in all) {
            if (!isFull(entry)) {
                kept += entry
                continue
            }
            val rest = packages(entry).filter { it != pkg }
            // Запись EvoDeck была единственной в этой паре — пара исчезает.
            if (rest.isEmpty()) continue
            kept += Entry(entry.name ?: IMMERSIVE, rest.joinToString(LIST_SEPARATOR.toString()))
        }
        if (kept.any { isFull(it) }) return render(kept)
        // Полного экрана не осталось: возвращаем чужие списки, которые были до нас.
        for (entry in parse(original)) {
            if (!isFull(entry)) continue
            val pkgs = packages(entry).filter { it != pkg }
            if (pkgs.isEmpty()) continue
            kept += Entry(entry.name ?: IMMERSIVE, pkgs.joinToString(LIST_SEPARATOR.toString()))
        }
        return render(kept)
    }

    /** Готовая shell-команда записи; пустое значение — удалить настройку. */
    fun writeCommand(value: String): String {
        val v = value.trim()
        return if (v.isEmpty()) "settings delete global $SETTING"
        else "settings put global $SETTING ${quote(v)}"
    }

    /** Восстановление/подавление подсказки immersive («проведите от края»). */
    fun confirmationCommand(original: String?): String {
        val v = value(original)
        return if (v.isEmpty()) "settings delete secure $CONFIRMATIONS"
        else "settings put secure $CONFIRMATIONS ${quote(v)}"
    }

    fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}

/**
 * Управление Яндекс Картами/Навигатором без отдельной native-библиотеки:
 * масштаб, полный экран, фоновый GPS, Wi-Fi-скан, системные анимации и
 * перезапуск.
 */
object MapsRuntime {

    /** id тумблера в [com.evolute.evodeck.feature.FeatureCatalog]. */
    const val FEATURE_FULLSCREEN = "maps_fullscreen"

    const val NAVI = "ru.yandex.yandexnavi"
    const val MAPS = "ru.yandex.yandexmaps"

    /** `am start` тяжёлого приложения (`-W` ждёт первый кадр), секунды. */
    private const val START_WAIT_S = 20

    private const val PREFS = "evodeck_maps"
    private const val KEY_PKG = "pkg"
    private const val KEY_POLICY = "policy_original"
    private const val KEY_CONFIRM = "immersive_confirm_original"

    /** Пакет, для которого мы реально включили полный экран (метка для восстановления). */
    private const val KEY_ACTIVE = "fullscreen_active"
    /** Сколько раз пытались вернуть панели после сбоя, чтобы не перезапускать скрипт вечно. */
    private const val KEY_TRIES = "fullscreen_restore_tries"

    /** Состояние тумблера живёт в prefs дашборда (`DashboardActivity`, prefs "features"). */
    private const val FEATURES_PREFS = "features"
    private val FEATURE_KEY = "f_" + FEATURE_FULLSCREEN
    private const val KEY_WIFI = "wifi_original"
    private const val KEY_ANIM = "anim_saved"
    private val ANIMS = listOf(
        "window_animation_scale",
        "transition_animation_scale",
        "animator_duration_scale"
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun installed(ctx: Context, pkg: String): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(pkg, 0)
        true
    }.getOrDefault(false)

    fun target(ctx: Context): String {
        val saved = prefs(ctx).getString(KEY_PKG, null)
        if (saved != null && installed(ctx, saved)) return saved
        return when {
            installed(ctx, NAVI) -> NAVI
            installed(ctx, MAPS) -> MAPS
            else -> NAVI
        }
    }

    fun setTarget(ctx: Context, pkg: String) {
        prefs(ctx).edit().putString(KEY_PKG, pkg).apply()
    }

    fun label(ctx: Context, pkg: String): String = when (pkg) {
        NAVI -> "Яндекс Навигатор"
        MAPS -> "Яндекс Карты"
        else -> pkg
    }

    fun component(adb: Adb, pkg: String): String? =
        adb.binderShell(
            "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER ${q(pkg)}"
        ).output.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("$pkg/") }

    /** Закрывает и заново открывает ЯН. */
    fun restart(adb: Adb, pkg: String): String {
        val comp = component(adb, pkg) ?: throw IllegalStateException("не найдена стартовая Activity")
        adb.binderShell("am force-stop ${q(pkg)}")
        val out = adb.binderShell(
            "am start -W -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -n ${q(comp)}",
            sec = START_WAIT_S
        ).output
        if (out.contains("Error", ignoreCase = true) || out.contains("Exception")) {
            throw IllegalStateException(out.lineSequence().lastOrNull { it.isNotBlank() } ?: "am start failed")
        }
        return "перезапущено: ${labelForPkg(pkg)}"
    }

    private fun labelForPkg(pkg: String) = when (pkg) {
        NAVI -> "Навигатор"
        MAPS -> "Карты"
        else -> pkg
    }

    /**
     * Полный экран Навигатора: `settings put global policy_control` с парой
     * `immersive.full=<pkg>` (скрывает статус-бар и панель навигации **окна
     * приложения**).
     *
     * Дополнительно приложение запускается в полноэкранном оконном режиме
     * (`am start --windowingMode 1`, штатный полноэкранный оконный режим).
     *
     * Панели `BottomCarSystemBar`/`TopCarSystemBar` принадлежат SeresSystemUI и
     * штатного способа их скрыть нет (см. [BottomBar]): `policy_control` до них не
     * достаёт. Поэтому после включения фактическое состояние панелей проверяется
     * по `dumpsys window`, и если они остались на экране — настройки откатываются,
     * а тумблер возвращает ошибку, а не «успех».
     *
     * Исходное значение policy_control и `immersive_mode_confirmations`
     * сохраняются в prefs при первом включении и возвращаются при выключении.
     * Запись проверяется чтением и разбором структуры (пары/списки пакетов), а не
     * подстрокой: если прошивка не применила настройку — откат и ошибка.
     */
    fun setFullscreen(adb: Adb, ctx: Context, pkg: String, on: Boolean): String {
        if (pkg.isBlank()) throw IllegalStateException("не выбран пакет карт")
        val previous = readPolicy(adb)
        return if (on) enableFullscreen(adb, ctx, pkg, previous) else
            disableFullscreen(adb, ctx, pkg, previous)
    }

    private fun enableFullscreen(adb: Adb, ctx: Context, pkg: String, previous: String): String {
        // Смена приложения: прошлый пакет убираем из policy_control, чтобы не
        // оставить полный экран у двух приложений и корректно вернуть исходное.
        var current = previous
        val active = prefs(ctx).getString(KEY_ACTIVE, null)
        if (active != null && active != pkg) {
            val original = prefs(ctx).getString(KEY_POLICY, null)
            writePolicy(adb, MapsFullscreen.disable(current, active, original))
            current = readPolicy(adb)
            prefs(ctx).edit().remove(KEY_POLICY).remove(KEY_CONFIRM).commit()
            Journal.line("Карты: прошлый полный экран для $active снят")
        }
        if (!prefs(ctx).contains(KEY_POLICY)) {
            // Если полный экран уже стоял (другое приложение или прошлый запуск без
            // prefs) — «прежним» считаем значение без записи пакета карт и без пакета
            // EvoDeck, если его держит «Полный экран EvoDeck» (иначе откат вернул бы его).
            val evo = com.evolute.evodeck.core.fullscreen.EvoFullscreen
            val original = evo.originalPolicy(
                current, pkg, if (evo.isActive(ctx)) ctx.packageName else null
            )
            // Метаданные отката пишем синхронно: при падении процесса apply() мог не
            // успеть, и выключение вернуло бы не то значение.
            prefs(ctx).edit().putString(KEY_POLICY, original).commit()
        }
        if (!prefs(ctx).contains(KEY_CONFIRM)) {
            prefs(ctx).edit()
                .putString(KEY_CONFIRM, readSetting(adb, "secure", MapsFullscreen.CONFIRMATIONS))
                .commit()
        }
        // Без этого Android 11 один раз показывает подсказку «проведите от края».
        val confirm = adb.binderShell(MapsFullscreen.confirmationCommand("confirmed"))
        if (confirm.exitCode != 0) {
            Journal.line("Карты: immersive-подсказку не подтвердить (${confirm.output.trim().take(80)})")
        }
        val wanted = MapsFullscreen.enable(current, pkg)
        writePolicy(adb, wanted)
        val actual = readPolicy(adb)
        if (!applied(wanted, actual)) {
            rollback(adb, ctx, current)
            markOff(ctx)
            throw IllegalStateException(
                "прошивка не применила policy_control (сейчас: ${actual.ifEmpty { "не задан" }})"
            )
        }
        val window = launchFullscreen(adb, pkg)
        if (window.mode != null && !BottomBar.isFullscreen(window.mode)) {
            rollback(adb, ctx, current)
            markOff(ctx)
            throw IllegalStateException(
                "приложение не в полноэкранном оконном режиме (mode=${window.mode})"
            )
        }
        // Панели скрываем только когда приложение карт реально на экране: иначе
        // BootReceiver/тумблер без Навигатора убрал бы панели у всех приложений.
        val bars = if (window.running) setSystemBars(ctx, adb, hide = true) else false
        val panels = probePanels(adb)
        val verdict = BottomBar.verdict(enabled = window.running, panels)
        val unknownFail = window.running && verdict.hidden == null && !bars
        if (window.running && (verdict.failed || unknownFail)) {
            rollback(adb, ctx, current)
            markOff(ctx)
            if (!com.evolute.evodeck.core.fullscreen.EvoFullscreen.holdsBars(ctx)) {
                setSystemBars(ctx, adb, hide = false)
            }
            Journal.line("Карты: полный экран откатан — ${verdict.text} (${window.text})")
            throw IllegalStateException(
                "панели SeresSystemUI не скрываются: ${verdict.text}. " +
                    if (!bars) {
                        "Агент SystemUI не сработал (нужен root/ADB и рабочий evo-inject)."
                    } else {
                        "Агент отчитался, но панели остались на экране."
                    }
            )
        }
        // Метка нужна, чтобы вернуть панели после перезапуска, даже если процесс упал.
        prefs(ctx).edit().putString(KEY_ACTIVE, pkg).commit()
        // Полосы скрыты на срок — дальше его продлевает BarHide.
        if (bars) BarHide.request(ctx, BarHide.RENEW_MS)
        val panelsText = if (window.running) verdict.text else "Навигатор не запущен, панели не трогали"
        Journal.line(
            "Карты: полный экран ВКЛ для $pkg · policy_control=$actual · " +
                "${window.text} · $panelsText"
        )
        return "полный экран включён: ${labelForPkg(pkg)} · $panelsText"
    }

    private fun disableFullscreen(adb: Adb, ctx: Context, pkg: String, current: String): String {
        val original = prefs(ctx).getString(KEY_POLICY, null)
        val wanted = MapsFullscreen.disable(current, pkg, original)
        writePolicy(adb, wanted)
        val actual = readPolicy(adb)
        // Чужой `immersive.full=*` убрать точечно нельзя:
        // не считаем это ошибкой, иначе тумблер залипнет во «включено» навсегда.
        val wildcard = MapsFullscreen.fullPackages(actual).contains(MapsFullscreen.WILDCARD)
        if (!wildcard && (MapsFullscreen.hasFullscreen(actual, pkg) || !applied(wanted, actual))) {
            throw IllegalStateException(
                "прошивка не сняла policy_control (сейчас: ${actual.ifEmpty { "не задан" }})"
            )
        }
        if (wildcard) Journal.line("Карты: в policy_control чужой '*', пакет EvoDeck не отслеживается")
        restoreConfirmations(adb, ctx)
        // Панели должны снова быть на экране. Если они всё ещё скрыты, оставляем
        // KEY_ACTIVE: следующий `recover` повторит show (иначе они останутся GONE
        // до перезапуска SystemUI без автоматического повтора).
        // «Полный экран EvoDeck» держит полосы скрытыми (тот же bar.hide) — не возвращаем их.
        val evoHolds = com.evolute.evodeck.core.fullscreen.EvoFullscreen.holdsBars(ctx)
        val shown = if (evoHolds) false else setSystemBars(ctx, adb, hide = false)
        val verdict = BottomBar.verdict(enabled = false, panels = probePanels(adb))
        val restored = evoHolds || verdict.hidden == false
        if (!restored) {
            Journal.line(
                "Карты: панели после выключения — ${verdict.text} (агент ${if (shown) "отчитался" else "не сработал"})"
            )
        }
        prefs(ctx).edit().remove(KEY_POLICY).remove(KEY_CONFIRM)
            .apply { if (restored) remove(KEY_ACTIVE) }
            .commit()
        Journal.line("Карты: полный экран ВЫКЛ для $pkg · policy_control=${actual.ifEmpty { "не задан" }} · ${verdict.text}")
        return "полный экран выключен: ${labelForPkg(pkg)}" +
            (if (!restored) " · ${verdict.text}" else "")
    }

    /**
     * Возврат панелей после перезапуска EvoDeck/ГУ: если тумблер выключен, а пакет
     * EvoDeck остался в `policy_control` (падение процесса, откат, убитое приложение),
     * снимаем настройку и восстанавливаем подсказку. Вызывается при открытии
     * раздела «Карты» ([MapsController.recover]) и не мешает включённому
     * тумблеру. `null` — всё согласовано, строка — что сделано/почему не вышло.
     */
    fun recover(adb: Adb, ctx: Context): String? {
        val active = prefs(ctx).getString(KEY_ACTIVE, null)
        val current = readPolicy(adb)
        val pkg = active?.takeIf { it.isNotBlank() } ?: target(ctx)
        if (!BottomBar.needsRecovery(intended(ctx), active, current, pkg)) {
            // Метки отката без активного состояния — мусор, чистим (панели при этом не трогаем).
            if (active == null && (pkg.isBlank() || !MapsFullscreen.fullPackages(current).contains(pkg)) &&
                (prefs(ctx).contains(KEY_POLICY) || prefs(ctx).contains(KEY_CONFIRM))
            ) {
                prefs(ctx).edit().remove(KEY_POLICY).remove(KEY_CONFIRM).commit()
            }
            return null
        }
        val result = runCatching { disableFullscreen(adb, ctx, pkg, current) }
            .map { msg ->
                Journal.line("Карты: панели восстановлены после перезапуска — $msg")
                msg
            }
            .getOrElse { e ->
                Journal.line("Карты: панели не восстановлены — ${e.message}")
                "панели не восстановлены: ${e.message}"
            }
        // Ограничить число попыток скрытия полос: если панели так и не вернулись, после
        // нескольких попыток перестаём пробовать (перезапуск SystemUI вернёт их сам).
        val tries = prefs(ctx).getInt(KEY_TRIES, 0) + 1
        if (prefs(ctx).contains(KEY_ACTIVE)) {
            if (tries >= 5) {
                prefs(ctx).edit().remove(KEY_ACTIVE).putInt(KEY_TRIES, 0).commit()
                Journal.line("Карты: панели не восстановлены за 5 попыток — оставляю SystemUI")
            } else {
                prefs(ctx).edit().putInt(KEY_TRIES, tries).commit()
            }
        } else {
            prefs(ctx).edit().putInt(KEY_TRIES, 0).commit()
        }
        return result
    }

    /** Пакет, для которого «Полный экран карт» сейчас включён (метка KEY_ACTIVE); null — выключен. */
    fun fullscreenActivePackage(ctx: Context): String? = runCatching {
        prefs(ctx.applicationContext).getString(KEY_ACTIVE, null)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Состояние тумблера «Полный экран» из prefs дашборда (единственный источник намерения). */
    private fun intended(ctx: Context): Boolean =
        ctx.getSharedPreferences(FEATURES_PREFS, Context.MODE_PRIVATE)
            .getBoolean(FEATURE_KEY, false)

    /**
     * Откат не должен оставлять тумблер «включённым» в prefs дашборда: обработчик
     * UI пишет `f_maps_fullscreen=true` до вызова, а при ошибке состояние не
     * возвращает. Пишем `false` синхронно, чтобы после перезапуска UI не врал.
     */
    private fun markOff(ctx: Context) {
        runCatching {
            ctx.getSharedPreferences(FEATURES_PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(FEATURE_KEY, false).commit()
        }
    }

    /** Запуск приложения в полноэкранном оконном режиме + проверка `mode=`. */
    private data class Window(val mode: String?, val text: String, val running: Boolean = false)

    private fun launchFullscreen(adb: Adb, pkg: String): Window {
        // Не поднимаем приложение сами: при включённом тумблере фича применяется и
        // на загрузке ГУ (BootReceiver), и «полный экран» не должен открывать
        // Навигатор вместо пользователя.
        val running = runCatching { adb.shell("pidof ${q(pkg)} 2>/dev/null").output.trim() }
            .getOrDefault("")
        if (running.isEmpty()) return Window(null, "окно: приложение не запущено", false)
        val comp = runCatching { component(adb, pkg) }.getOrNull()
        if (comp.isNullOrBlank()) {
            Journal.line("Карты: стартовая активность $pkg не найдена — режим окна не менялся")
            return Window(null, "окно: активность не найдена", true)
        }
        var out = adb.binderShell(BottomBar.startCommand(comp), START_WAIT_S).output
        if (out.contains("Unknown option", ignoreCase = true) ||
            out.contains("Error:", ignoreCase = true) || out.contains("Exception")
        ) {
            // Старая прошивка без --windowingMode: запускаем как есть, но честно скажем.
            out = adb.binderShell(BottomBar.plainStartCommand(comp), START_WAIT_S).output
            Journal.line("Карты: am без --windowingMode (${out.trim().take(100)})")
            return Window(null, "окно: --windowingMode не поддерживается", true)
        }
        val mode = BottomBar.modeOf(adb.shell(BottomBar.modeProbeCommand()).output, pkg)
        val text = when {
            BottomBar.isFullscreen(mode) -> "окно: fullscreen"
            mode != null -> "окно: $mode"
            else -> "окно: режим не подтверждён"
        }
        if (!BottomBar.isFullscreen(mode)) Journal.line("Карты: $text (ожидался fullscreen)")
        return Window(mode, text, true)
    }

    /** Состояние панелей по `dumpsys window`; ошибка чтения — «не подтверждено», не «скрыто». */
    private fun probePanels(adb: Adb): BottomBar.Panels {
        val unknown = BottomBar.Panels(BottomBar.Visibility.UNKNOWN, BottomBar.Visibility.UNKNOWN)
        return runCatching { BottomBar.parse(adb.shell(BottomBar.probeCommand()).output) }
            .getOrElse {
                Journal.line("Карты: панели не проверены (${it.message})")
                unknown
            }
    }

    /**
     * Панели SeresSystemUI — чужие окна SystemUI, `policy_control` до них не достаёт. Скрывает и
     * возвращает их нативный хук в `com.android.systemui` через `evo-barhide-apply.sh` ([BarHide]).
     * `true` — хук подтвердил; причина отказа — в [BarHide.lastError] и журнале.
     */
    @Suppress("UNUSED_PARAMETER")
    internal fun setSystemBars(ctx: Context, adb: Adb, hide: Boolean): Boolean = BarHide.set(ctx, hide)

    /**
     * Совпадает ли применённое значение с желаемым **по структуре**: тот же набор
     * пакетов в `immersive.full` и те же чужие пары. Порядок и пробелы прошивка
     * может нормализовать, поэтому текст не сравниваем.
     */
    private fun applied(wanted: String, actual: String): Boolean =
        MapsFullscreen.fullPackages(actual).toSet() == MapsFullscreen.fullPackages(wanted).toSet() &&
            MapsFullscreen.foreign(actual) == MapsFullscreen.foreign(wanted)

    /** Неудачная запись: возвращаем policy_control и подсказку, prefs оставляем для повтора. */
    private fun rollback(adb: Adb, ctx: Context, previous: String) {
        runCatching { writePolicy(adb, previous) }
        restoreConfirmations(adb, ctx)
        Journal.line("Карты: полный экран откатан к «${previous.ifEmpty { "не задан" }}»")
    }
    /** Возврат `immersive_mode_confirmations` к сохранённому значению (подсказка одноразовая). */
    private fun restoreConfirmations(adb: Adb, ctx: Context) {
        val original = prefs(ctx).getString(KEY_CONFIRM, null) ?: return
        runCatching { adb.binderShell(MapsFullscreen.confirmationCommand(original)) }
        prefs(ctx).edit().remove(KEY_CONFIRM).commit()
    }

    private fun readPolicy(adb: Adb): String =
        MapsFullscreen.value(adb.binderShell("settings get global ${MapsFullscreen.SETTING}").output)

    private fun readSetting(adb: Adb, table: String, key: String): String =
        MapsFullscreen.value(adb.binderShell("settings get $table $key").output)

    private fun writePolicy(adb: Adb, value: String) {
        val r = adb.binderShell(MapsFullscreen.writeCommand(value))
        val out = r.output.trim()
        if (r.exitCode != 0 || out.startsWith("Error") || out.contains("Exception")) {
            throw IllegalStateException(
                "policy_control не записан: ${out.lineSequence().lastOrNull { it.isNotBlank() } ?: "exit ${r.exitCode}"}".take(200)
            )
        }
    }

    fun setBgGps(adb: Adb, pkg: String, on: Boolean): String {
        return if (on) {
            for (perm in listOf(
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION",
                "android.permission.ACCESS_BACKGROUND_LOCATION"
            )) {
                adb.binderShell("pm grant ${q(pkg)} $perm")
            }
            adb.binderShell("appops set ${q(pkg)} FINE_LOCATION allow")
            adb.binderShell("appops set ${q(pkg)} COARSE_LOCATION allow")
            adb.shell("dumpsys deviceidle whitelist +${q(pkg)}")
            "фоновый GPS разрешён"
        } else {
            adb.binderShell("pm revoke ${q(pkg)} android.permission.ACCESS_BACKGROUND_LOCATION")
            adb.shell("dumpsys deviceidle whitelist -${q(pkg)}")
            "фоновый GPS выключен"
        }
    }

    fun setWifiScan(adb: Adb, ctx: Context, on: Boolean): String {
        val current = adb.binderShell("settings get global wifi_scan_throttle_enabled").output.trim()
        return if (on) {
            if (!prefs(ctx).contains(KEY_WIFI)) {
                prefs(ctx).edit().putString(KEY_WIFI, current).apply()
            }
            adb.binderShell("settings put global wifi_scan_throttle_enabled 0")
            "лимит Wi-Fi-сканирования снят"
        } else {
            val original = prefs(ctx).getString(KEY_WIFI, null)
            if (original == null || original == "null") {
                adb.binderShell("settings delete global wifi_scan_throttle_enabled")
            } else {
                adb.binderShell("settings put global wifi_scan_throttle_enabled ${q(original)}")
            }
            prefs(ctx).edit().remove(KEY_WIFI).apply()
            "лимит Wi-Fi-сканирования восстановлен"
        }
    }

    fun setAnimations(adb: Adb, ctx: Context, on: Boolean): String {
        return if (on) {
            if (!prefs(ctx).contains(KEY_ANIM)) {
                val saved = ANIMS.joinToString("\n") { key ->
                    "$key=${adb.binderShell("settings get global $key").output.trim()}"
                }
                prefs(ctx).edit().putString(KEY_ANIM, saved).apply()
            }
            for (key in ANIMS) adb.binderShell("settings put global $key 0")
            "системные анимации выключены"
        } else {
            val saved = prefs(ctx).getString(KEY_ANIM, null)
                ?: return "сохранённых значений нет"
            for (line in saved.lineSequence().filter { it.contains('=') }) {
                val key = line.substringBefore('=')
                val value = line.substringAfter('=')
                val current = adb.binderShell("settings get global $key").output.trim()
                if (current == "0" || current == "0.0") {
                    if (value.isBlank() || value == "null") {
                        adb.binderShell("settings delete global $key")
                    } else {
                        adb.binderShell("settings put global $key ${q(value)}")
                    }
                }
            }
            prefs(ctx).edit().remove(KEY_ANIM).apply()
            "прежние анимации восстановлены"
        }
    }

    private fun q(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
