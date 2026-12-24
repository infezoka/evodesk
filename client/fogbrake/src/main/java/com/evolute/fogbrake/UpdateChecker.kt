package com.evolute.fogbrake

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Обновления FogBrake со сервера (в публичной ветке не настроен).
 *
 * Сервер тот же, что у EvoDeck: /v1/app/latest?channel=fogbrake-test.
 * APK скачивается с X-Api-Key, проверяется по sha256 и ставится через
 * root-ADB (`pm install`), потому что на ГУ обычный установщик ограничен.
 */
object UpdateChecker {
    /** Адрес logsrv. В публичной ветке — плейсхолдер: укажите сервер. */
    const val BASE_URL = "https://logs.example.com"
    /** Ключ только на чтение обновлений; не даёт писать логи. */
    // В публичной ветке ключ не хранится: задайте LOG_API_KEY перед сборкой.
    const val API_KEY = ""
    /** Без сервера и ключа обновления не проверяются. */
    val CONFIGURED: Boolean = API_KEY.isNotBlank() && "example.com" !in BASE_URL
    /** В debug — тестовый канал, в release — fogbrake. */
    val CHANNEL: String = BuildConfig.UPDATE_CHANNEL

    data class Latest(
        val versionCode: Int,
        val versionName: String,
        val sha256: String,
        val size: Long,
        val notes: String
    )

    fun latest(): Latest? {
        if (!CONFIGURED) return null
        val text = get("/v1/app/latest?channel=$CHANNEL") ?: return null
        val o = JSONObject(text)
        val vc = o.optInt("versionCode", -1)
        if (vc < 0) return null
        return Latest(
            versionCode = vc,
            versionName = o.optString("versionName", "?"),
            sha256 = o.optString("sha256", ""),
            size = o.optLong("size", 0),
            notes = o.optString("notes", "")
        )
    }

    fun download(dst: File, info: Latest): Boolean {
        if (!CONFIGURED) return false
        val url = "$BASE_URL/v1/app/download?channel=$CHANNEL"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.setRequestProperty("X-Api-Key", API_KEY)
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        return try {
            if (conn.responseCode !in 200..299) return false
            FileOutputStream(dst).use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(64 * 1024)
                    var n = input.read(buf)
                    while (n >= 0) {
                        out.write(buf, 0, n)
                        n = input.read(buf)
                    }
                }
            }
            if (info.size <= 0 || dst.length() != info.size) {
                dst.delete()
                return false
            }
            if (info.sha256.isBlank() ||
                !sha256(dst).equals(info.sha256, ignoreCase = true)
            ) {
                dst.delete()
                return false
            }
            true
        } catch (_: Throwable) {
            runCatching { dst.delete() }
            false
        } finally {
            conn.disconnect()
        }
    }

    /** Ставит APK через root-ADB. Возвращает вывод pm install. */
    @Throws(IOException::class)
    fun install(ctx: Context, apk: File): String {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val pi = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw IOException("не удалось прочитать скачанный APK")
        if (pi.packageName != ctx.packageName) {
            throw IOException("APK другого приложения: ${pi.packageName ?: "?"}")
        }
        val incomingCode = if (Build.VERSION.SDK_INT >= 28) {
            pi.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pi.versionCode.toLong()
        }
        if (incomingCode <= BuildConfig.VERSION_CODE.toLong()) {
            throw IOException("APK не новее установленного")
        }
        val expected = BuildConfig.EXPECTED_CERT_SHA256
        val incoming = signerSha(pi)
        if (expected.isNotBlank()) {
            if (incoming == null || !incoming.equals(expected, ignoreCase = true)) {
                throw IOException("подпись APK не совпадает с ожидаемой")
            }
        } else {
            val own = runCatching {
                signerSha(pm.getPackageInfo(ctx.packageName, flags))
            }.getOrNull()
            if (own != null && incoming != null && !own.equals(incoming, ignoreCase = true)) {
                throw IOException("подпись APK не совпадает с установленной")
            }
        }
        val adb = Adb(ctx)
        try {
            adb.connect()
            val remote = "/data/local/tmp/fogbrake-update.apk"
            if (!adb.push(apk, remote, 0b110100100)) {
                throw IOException("не удалось отправить APK на устройство")
            }
            // Установка, удаление и подъём автоматики одной командой: процесс приложения
            // убивают сразу после pm install, а оболочка-потомок продолжает работу.
            // Без этого после обновления автоматика молча ждала бы перезагрузки:
            // MY_PACKAGE_REPLACED не даёт права стартовать foreground-сервис.
            return adb.shell(
                "pm install -r $remote; rm -f $remote; " +
                    "am start-foreground-service -n com.evolute.fogbrake/.FogBrakeService"
            ).output
        } finally {
            adb.close()
        }
    }

    private fun signerSha(info: PackageInfo): String? {
        val sigs = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        }
        val cert = sigs?.firstOrNull() ?: return null
        return MessageDigest.getInstance("SHA-256").digest(cert.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n = input.read(buf)
            while (n >= 0) {
                md.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun get(path: String): String? {
        val conn = URL(BASE_URL + path).openConnection() as HttpURLConnection
        conn.setRequestProperty("X-Api-Key", API_KEY)
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
