package com.evolute.evodeck.core.apps

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.evolute.evodeck.core.Adb

/**
 * Перезапуск сторонних приложений из EvoDeck (кнопка в разделе «Программы»).
 *
 * В список не попадают: системные/вендорские приложения (FLAG_SYSTEM /
 * FLAG_UPDATED_SYSTEM_APP, sourceDir в /system, /vendor, /product, /system_ext,
 * /apex, /odm), сам EvoDeck, Яндекс Навигатор/Карты и стандартные `com.seres.*` /
 * `com.ts.*` / `com.android.*`.
 */
object AppRestart {

    data class Entry(
        val packageName: String,
        val label: String,
        val component: String
    )

    private val EXCLUDED_PREFIXES = listOf(
        "com.android.", "com.seres.", "com.ts.", "com.qualcomm.",
        "org.codeaurora.", "vendor."
    )
    private val EXCLUDED_PACKAGES = setOf(
        "android", "ru.yandex.yandexnavi", "ru.yandex.yandexmaps"
    )
    private val SYSTEM_PATHS = listOf(
        "/system/", "/vendor/", "/product/", "/system_ext/", "/apex/", "/odm/"
    )

    fun isExcludedPackage(pkg: String, self: String = "com.evolute.evodeck"): Boolean {
        val p = pkg.trim()
        if (p.isEmpty() || p == self) return true
        if (p in EXCLUDED_PACKAGES) return true
        return EXCLUDED_PREFIXES.any { p.startsWith(it) }
    }

    /** Чистая проверка пригодности пакета для списка перезапуска. */
    fun isEligible(
        pkg: String,
        flags: Int,
        sourceDir: String?,
        self: String = "com.evolute.evodeck"
    ): Boolean {
        if (isExcludedPackage(pkg, self)) return false
        if (flags and ApplicationInfo.FLAG_SYSTEM != 0) return false
        if (flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0) return false
        val dir = sourceDir.orEmpty()
        if (dir.isNotEmpty() && SYSTEM_PATHS.any { dir.startsWith(it) }) return false
        return true
    }

    fun entries(ctx: Context): List<Entry> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { pm.queryIntentActivities(intent, 0) }.getOrDefault(emptyList())
        val self = ctx.packageName
        return resolved.asSequence().mapNotNull { info ->
            val ai = info.activityInfo ?: return@mapNotNull null
            val app = ai.applicationInfo ?: return@mapNotNull null
            val pkg = ai.packageName ?: return@mapNotNull null
            if (!isEligible(pkg, app.flags, app.sourceDir, self)) return@mapNotNull null
            val label = runCatching { info.loadLabel(pm).toString() }.getOrNull().orEmpty().ifBlank { pkg }
            val component = ComponentName(pkg, ai.name).flattenToString()
            Entry(pkg, label, component)
        }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }.toList()
    }

    /**
     * Перезапуск: `am force-stop` → `am start` launcher-activity, всё под
     * сроком [Adb.binderShell] (на F515 `am`/`cmd` могут зависать).
     * Fallback — `monkey -p`. Возвращает строку для UI/журнала.
     */
    fun restart(adb: Adb, entry: Entry): String {
        val pkg = entry.packageName
        val before = pidOf(adb, pkg)
        runCatching { adb.binderShell("am force-stop ${q(pkg)}", 5) }
        runCatching {
            adb.binderShell(
                "am start -W -a android.intent.action.MAIN " +
                    "-c android.intent.category.LAUNCHER -n ${q(entry.component)}", 10
            )
        }
        var after = waitPid(adb, pkg)
        if (after.isEmpty()) {
            adb.shell("timeout -s KILL 8 monkey -p ${q(pkg)} -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; true")
            after = waitPid(adb, pkg)
        }
        if (after.isEmpty()) {
            throw IllegalStateException("приложение не запустилось после перезапуска")
        }
        return if (before.isNotEmpty() && before == after) {
            "перезапущено (pid $after)"
        } else {
            "перезапущено (pid $after)"
        }
    }

    private fun waitPid(adb: Adb, pkg: String): String {
        for (i in 0 until 8) {
            val p = pidOf(adb, pkg)
            if (p.isNotEmpty()) return p
            Thread.sleep(400)
        }
        return ""
    }

    private fun pidOf(adb: Adb, pkg: String): String =
        runCatching {
            adb.shell("pidof ${q(pkg)} 2>/dev/null").output.trim()
                .split(Regex("\\s+")).firstOrNull().orEmpty()
        }.getOrDefault("")

    private fun q(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
