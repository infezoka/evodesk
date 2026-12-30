package com.evolute.evodeck.core.backup

import com.evolute.evodeck.core.Adb
import java.util.Locale

/** Один APK из бэкапа: имя файла в каталоге бэкапа и ожидаемый sha256. */
data class BackupApk(val name: String, val sha256: String)

/**
 * Разобранный `manifest.txt` бэкапа приложения.
 * [dir] — каталог на устройстве, где лежат APK и сам манифест.
 */
data class Backup(
    val dir: String,
    val pkg: String,
    val label: String,
    val version: String,
    val created: String,
    val apks: List<BackupApk>
) {
    /**
     * Base APK: имя без `split` и `config.`. Если такого нет — первый из манифеста.
     * Split-APK в v1 не устанавливаются, но проверяются вместе с base.
     */
    fun baseApk(): BackupApk? {
        val exact = apks.firstOrNull { it.name.equals("base.apk", ignoreCase = true) }
        if (exact != null) return exact
        // Без точного base.apk не угадываем: split/config отдельно не установится.
        return apks.firstOrNull { apk ->
            val n = apk.name.lowercase(Locale.ROOT)
            !n.contains("split") && !n.contains("config.") && n.endsWith(".apk")
        }
    }
}

/** Результат сверки одного файла бэкапа с манифестом. */
data class Check(val name: String, val expected: String, val actual: String, val ok: Boolean)

/**
 * Манифест бэкапа APK: чтение, разбор и проверка sha256 по файлам на устройстве.
 *
 * Формат (пишется в `DashboardActivity.backupApp`):
 * ```
 * package=com.example.app
 * label=Example App
 * version=4.21
 * created=20261209-140511
 * apk=base.apk sha256=<64 hex>
 * ```
 * Слой только читает: ни копирования, ни установки, ни записи на устройство.
 */
object BackupManifest {

    private const val NAME = "manifest.txt"

    /**
     * Разбирает текст манифеста. `null` — файл не похож на манифест бэкапа:
     * нет пакета или ни одного APK.
     */
    fun parse(text: String, dir: String = ""): Backup? {
        var pkg = ""
        var label = ""
        var version = ""
        var created = ""
        val apks = ArrayList<BackupApk>()

        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            when {
                line.startsWith("package=") -> pkg = line.removePrefix("package=").trim()
                line.startsWith("label=") -> label = line.removePrefix("label=").trim()
                line.startsWith("version=") -> version = line.removePrefix("version=").trim()
                line.startsWith("created=") -> created = line.removePrefix("created=").trim()
                line.startsWith("apk=") -> {
                    val body = line.removePrefix("apk=").trim()
                    if (body.isEmpty()) continue
                    val marker = body.indexOf(" sha256=")
                    val name: String
                    val hash: String
                    if (marker >= 0) {
                        name = body.substring(0, marker).trim()
                        hash = body.substring(marker + " sha256=".length).trim()
                    } else {
                        name = body
                        hash = ""
                    }
                    if (name.isNotEmpty() && safeName(name)) {
                        apks += BackupApk(name, hash.lowercase(Locale.ROOT))
                    }
                }
            }
        }
        if (pkg.isBlank() || apks.isEmpty()) return null
        return Backup(dir, pkg, label, version, created, apks)
    }

    /** Каталоги с `manifest.txt` в [dir] и на уровень глубже — только чтение через root-shell. */
    fun manifests(adb: Adb, dir: String): List<String> {
        val clean = dir.trim().trimEnd('/')
        if (clean.isEmpty() || !clean.startsWith("/")) return emptyList()
        val out = adb.shell("find ${sh(clean)} -maxdepth 2 -name $NAME 2>/dev/null").output
        return out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && it.endsWith(NAME) && !it.contains('\u0000') }
            .distinct()
            .toList()
    }

    /** Читает и разбирает манифест по пути на устройстве. */
    fun load(adb: Adb, path: String): Backup? {
        val text = adb.shell("cat ${sh(path)} 2>/dev/null").output
        return parse(text, path.substringBeforeLast('/', ""))
    }

    /**
     * Сверяет sha256 всех APK манифеста с файлами в [dir]. Только `sha256sum`,
     * ничего не меняет. Пустой ожидаемый хеш считается несовпадением.
     */
    fun verify(adb: Adb, dir: String, backup: Backup): List<Check> {
        val base = dir.trimEnd('/')
        return backup.apks.map { apk ->
            val actual = runCatching {
                adb.shell("sha256sum ${sh("$base/${apk.name}")} 2>/dev/null")
                    .output.substringBefore(' ').trim()
            }.getOrDefault("")
            val expected = apk.sha256.trim().lowercase(Locale.ROOT)
            Check(
                name = apk.name,
                expected = expected,
                actual = actual,
                ok = expected.isNotEmpty() && actual.equals(expected, ignoreCase = true)
            )
        }
    }

    private fun sh(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** Имя файла из манифеста: только basename, без `..` и разделителей. */
    fun safeName(name: String): Boolean =
        name.isNotBlank() &&
            !name.contains('/') &&
            !name.contains('\\') &&
            name != "." &&
            name != ".." &&
            !name.contains('\u0000')
}
