package com.evolute.evodeck.core

import android.content.Context
import java.io.IOException

/**
 * Копии `evo.dex` от [AdbShell] — `agents/` (климат, кнопки руля, звук, AVAS) и `apply/` (`EvoAdapter`, прямой `EvoCar`) — прямо перед запуском.
 *
 * Метка `.stage` говорит, что раскладка когда-то прошла, а не что файл цел. [EvoDexGuard] сверяет копии один раз при старте; здесь — перед каждым
 * `app_process`: копия повреждена — восстанавливаем с проверенного основного файла, не вышло — не запускаем и отдаём причину.
 */
internal object StagedDex {
    const val AGENTS = "agents/evo.dex"
    const val APPLY = "apply/evo.dex"

    /** Какая копия нужна скрипту. null — `evo.dex` он не запускает; выключить кнопки руля можно и без него. */
    fun needed(script: String, args: List<String>): String? = when (script.removeSuffix(".sh")) {
        "evo-car", "evo-adapter" -> APPLY
        "evo-audio-apply", "evo-avas-apply" -> AGENTS
        "evo-keys-apply" -> if (args.firstOrNull() == "off") null else AGENTS
        else -> null
    }

    /** null — [copy] цела, запускать можно; иначе причина. Обрыв ADB — исключение: о файле ничего не известно. */
    fun prepare(ctx: Context, adb: Adb, copy: String): String? {
        val asset = ctx.assets.open("evodeck/evo.dex").use { it.readBytes() }
        val want = EvoDexGuard.Want(asset.size.toLong(), EvoDex.sha256(asset), com.evolute.evodeck.BuildConfig.VERSION_CODE)
        return check(copy, want, { cmd -> adb.shell(cmd) }, { EvoDex.prepare(ctx, adb) }, { Journal.line("evo.dex: $it") })
    }

    /** Без Android. [main] — раскладка основного файла: null или причина отказа. */
    internal fun check(
        copy: String,
        want: EvoDexGuard.Want,
        shell: (String) -> ShellResult,
        main: () -> String?,
        note: (String) -> Unit = {}
    ): String? {
        fun damage(): String? {
            val r = EvoDexGuard.parse(shell(EvoDexGuard.inspectCommand()).output) ?: throw IOException("ADB оборвал проверку evo.dex")
            return EvoDexGuard.damage(r.copies[copy], want)
        }
        val was = damage() ?: return null
        // С непроверенного основного файла не копируем: порча разошлась бы дальше.
        main()?.let { return "$copy: $was, основной файл не готов: $it" }
        val cp = shell(EvoDexGuard.copyCommand(copy))
        val left = damage()
        if (left == null) {
            note("копия $copy была повреждена ($was), восстановлена")
            return null
        }
        val why = cp.output.trim().replace('\n', ' ').take(100)
        return "$copy: $left, восстановить не удалось" + if (why.isEmpty()) "" else " ($why)"
    }
}
