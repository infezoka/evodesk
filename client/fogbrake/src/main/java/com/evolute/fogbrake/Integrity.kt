package com.evolute.fogbrake

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * Проверка подписи APK.
 *
 * Release-сборка знает SHA-256 сертификата, которым подписана. Если APK
 * пересобрали и подписали другим ключом, приложение откажется работать.
 * Debug-сборка проверку пропускает (EXPECTED_CERT_SHA256 пустой).
 *
 * Это не абсолютная защита: проверку можно вырезать патчем, но она
 * отсекает простое перепаковывание и переподпись.
 */
object Integrity {

    fun check(ctx: Context): Boolean {
        val expected = BuildConfig.EXPECTED_CERT_SHA256
        if (expected.isBlank()) return true
        return try {
            val pm = ctx.packageManager
            val signatures = if (Build.VERSION.SDK_INT >= 28) {
                pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES).signatures
            }
            val cert = signatures?.firstOrNull()?.toByteArray() ?: return false
            val digest = MessageDigest.getInstance("SHA-256").digest(cert)
                .joinToString("") { "%02x".format(it) }
            digest.equals(expected, ignoreCase = true)
        } catch (_: Throwable) {
            false
        }
    }
}
