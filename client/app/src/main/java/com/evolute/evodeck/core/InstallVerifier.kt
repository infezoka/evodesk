package com.evolute.evodeck.core

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest

/**
 * Проверка результата установки APK без доверия тексту `pm install`.
 * Источник истины — PackageManager: versionCode, lastUpdateTime, подпись.
 */
object InstallVerifier {

    enum class Code { CORRUPT, SIGNATURE, DOWNGRADE, FAILED, UNKNOWN }

    sealed class Outcome {
        data class Success(
            val pkg: String,
            val versionName: String,
            val versionCode: Long
        ) : Outcome()

        data class Failure(val code: Code, val message: String) : Outcome()
    }

    data class ApkInfo(
        val pkg: String,
        val versionCode: Long,
        val versionName: String,
        val size: Long,
        val sha256: String,
        val signer: String?
    )

    fun inspectLocal(ctx: Context, file: File): ApkInfo? = runCatching {
        val pm = ctx.packageManager
        val info = pm.getPackageArchiveInfo(file.absolutePath, signerFlags()) ?: return null
        ApkInfo(
            pkg = info.packageName,
            versionCode = versionCode(info),
            versionName = info.versionName ?: "?",
            size = file.length(),
            sha256 = sha256(file),
            signer = signer(info)
        )
    }.getOrNull()

    /**
     * Подпись запрашивается вместе с пакетом: без флага Android оставляет её пустой, [signerOf]
     * всегда даёт null, и `AdbShell.installApk` отклоняет любое обновление.
     */
    fun installed(ctx: Context, pkg: String): PackageInfo? = runCatching {
        ctx.packageManager.getPackageInfo(pkg, signerFlags())
    }.getOrNull()

    fun signerOf(info: PackageInfo): String? = runCatching { signer(info) }.getOrNull()

    /**
     * Ищет пакет, обновлённый после startMs. Нужен для APK с флешки, когда имя
     * пакета заранее неизвестно.
     */
    fun newestSince(ctx: Context, startMs: Long): PackageInfo? = runCatching {
        @Suppress("DEPRECATION")
        ctx.packageManager.getInstalledPackages(0)
            .filter { it.lastUpdateTime >= startMs - 3_000 }
            .maxByOrNull { it.lastUpdateTime }
    }.getOrNull()

    fun verifyAfterInstall(
        ctx: Context,
        expected: ApkInfo?,
        startMs: Long
    ): Outcome {
        val info = expected?.let { installed(ctx, it.pkg) } ?: newestSince(ctx, startMs)
            ?: return Outcome.Failure(Code.FAILED, "пакет не найден после установки")

        if (expected != null) {
            if (info.lastUpdateTime < startMs - 3_000) {
                return Outcome.Failure(Code.FAILED, "версия не обновилась")
            }
            val actualVersion = versionCode(info)
            if (actualVersion < expected.versionCode) {
                return Outcome.Failure(
                    Code.DOWNGRADE,
                    "установлена версия ${actualVersion}, ожидалась ${expected.versionCode}"
                )
            }
            val actualSigner = signerOf(info)
            if (expected.signer != null && actualSigner != null && actualSigner != expected.signer) {
                return Outcome.Failure(Code.SIGNATURE, "подпись не совпадает с APK")
            }
        }
        return Outcome.Success(info.packageName, info.versionName ?: "?", versionCode(info))
    }

    fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()

    // ---- проверки через root-shell: видят все пакеты, не зависят от видимости и часов

    data class PkgState(val versionCode: Long, val lastUpdate: String)

    fun state(adb: Adb, pkg: String): PkgState? = runCatching {
        val out = adb.shell("dumpsys package $pkg | grep -E 'versionCode=|lastUpdateTime='").output
        val vc = Regex("versionCode=(\\d+)").find(out)?.groupValues?.get(1)?.toLongOrNull() ?: return null
        val lu = Regex("lastUpdateTime=([^\\n]+)").find(out)?.groupValues?.get(1)?.trim() ?: ""
        PkgState(vc, lu)
    }.getOrNull()

    fun allVersions(adb: Adb): Map<String, Long> = runCatching {
        adb.binderShell("pm list packages --show-versioncode", 20)
            .output.lines()
            .mapNotNull { line ->
                val pkg = Regex("package:(\\S+)").find(line)?.groupValues?.get(1) ?: return@mapNotNull null
                val vc = Regex("versionCode:(\\d+)").find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                pkg to vc
            }.toMap()
    }.getOrDefault(emptyMap())

    fun fileInfo(adb: Adb, path: String): Pair<Long, String>? = runCatching {
        val size = adb.shell("stat -c %s '$path' 2>/dev/null").output.trim().toLongOrNull() ?: return null
        val sha = adb.shell("sha256sum '$path' 2>/dev/null").output.trim().substringBefore(' ')
        if (size <= 0 || sha.isBlank()) null else size to sha
    }.getOrNull()

    fun installedSha(adb: Adb, pkg: String): String? = runCatching {
        val path = adb.binderShell("pm path $pkg | head -1 | sed 's/package://'").output.trim()
        if (path.isBlank()) return null
        adb.shell("sha256sum '$path' 2>/dev/null").output.trim().substringBefore(' ')
    }.getOrNull()

    fun md5(file: File): String = runCatching {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    fun sha256(file: File): String = runCatching {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    /** Флаг, без которого [signer] нечего читать: один и тот же для файла и для установленного пакета. */
    private fun signerFlags(): Int =
        if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES

    private fun signer(info: PackageInfo): String? {
        val bytes: ByteArray? = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.firstOrNull()?.toByteArray()
        }
        if (bytes == null) return null
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
