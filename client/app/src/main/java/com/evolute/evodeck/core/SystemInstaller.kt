package com.evolute.evodeck.core

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.evolute.evodeck.api.InstallResultReceiver
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

/** Поставить сейчас нельзя, но сам APK исправен: скачанный файл не удаляем. */
class InstallUnavailable(message: String) : IOException(message)

/**
 * Запасная установка без ADB или когда не запускается evod: обычная сессия PackageInstaller от имени EvoDeck с системным подтверждением.
 * Основной путь — [EvodInstaller] (root). Прошивка F515 пускает сторонние установки, только пока на месте подмена
 * `install_config.json` ([InstallAllowBridge]), а её ставит root-ADB и снимает перезагрузка. Поэтому после ребута без
 * ADB путь обычно закрыт: говорим об этом сразу. Замок не обходим. На машине не проверено.
 */
object SystemInstaller {

    private const val WAIT_MS = 180_000L
    private const val POLL_MS = 500L

    @Throws(IOException::class)
    fun install(ctx: Context, file: File, expected: InstallVerifier.ApkInfo, adb: Boolean = false): String {
        val app = ctx.applicationContext
        val lock = SystemInstallPolicy.lock(SystemInstallPolicy.CONFIGS.map(::read), read("/proc/self/mounts"))
        Journal.line("install: ${if (adb) "evod не запустился" else "без ADB"}, системный установщик; запрет прошивки: ${lock.title}")
        if (lock == SystemInstallPolicy.Lock.CLOSED) throw InstallUnavailable(SystemInstallPolicy.closedText(adb))

        app.filesDir.listFiles { f -> f.name.startsWith("install-result-") }?.forEach { it.delete() }
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val installer = app.packageManager.packageInstaller
        var session = -1
        var finished = false
        try {
            session = installer.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(expected.pkg)
                    setSize(file.length())
                }
            )
            installer.openSession(session).use { s ->
                write(s, file, expected.sha256)
                s.commit(resultIntent(app, session, nonce).intentSender)
            }
            val result = File(app.filesDir, "install-result-$session.json")
            var asked = false
            // Самообновление сюда не вернётся: замена пакета убивает процесс, итог покажет UpdateReplacedReceiver.
            val status = Deadline.after(WAIT_MS).retry(POLL_MS) {
                val o = runCatching { JSONObject(result.readText()) }.getOrNull()?.takeIf { it.optString("nonce") == nonce }
                val name = o?.optString("name").orEmpty()
                if (name == SystemInstallPolicy.PENDING) asked = true
                if (o == null || name == SystemInstallPolicy.PENDING) null else name to o.optString("message")
            }
            finished = status != null
            runCatching { result.delete() }
            val problem = SystemInstallPolicy.problem(status?.first, status?.second.orEmpty(), asked)
            if (problem != null) {
                throw if (SystemInstallPolicy.apkIsFine(status?.first)) InstallUnavailable(problem) else ApkRejected(problem)
            }
            // Система сообщила об успехе; сверяем, что стоит именно этот APK. Пакета не видно — судить не по чему.
            InstallVerifier.installed(app, expected.pkg)?.let { now ->
                SystemInstallPolicy.mismatch(expected, InstallVerifier.versionCode(now), InstallVerifier.signerOf(now))
                    ?.let { throw InstallUnavailable(it) }
            }
            return "Success ${expected.pkg} ${expected.versionName} (${expected.versionCode})"
        } catch (e: IOException) {
            throw e
        } catch (e: RuntimeException) {
            throw InstallUnavailable("системный установщик отказал: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (session > 0 && !finished) runCatching { installer.abandonSession(session) }
        }
    }

    private fun write(s: PackageInstaller.Session, file: File, sha256: String) {
        val md = MessageDigest.getInstance("SHA-256")
        s.openWrite("base.apk", 0, file.length()).use { out ->
            file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var n = input.read(buf)
                while (n >= 0) {
                    out.write(buf, 0, n)
                    md.update(buf, 0, n)
                    n = input.read(buf)
                }
            }
            s.fsync(out)
        }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (!got.equals(sha256, ignoreCase = true)) throw ApkRejected("файл изменился при передаче (sha256 не совпал)")
    }

    /** Тот же приёмник и поля, что у EvoInstall: проверка подтверждения уже там. */
    private fun resultIntent(app: Context, session: Int, nonce: String): PendingIntent {
        val intent = Intent(app, InstallResultReceiver::class.java)
            .putExtra("evo_session", session)
            .putExtra("evo_nonce", nonce)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        // Статус дописывает система, поэтому на Android 12+ нужен изменяемый.
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(app, session, intent, PendingIntent.FLAG_UPDATE_CURRENT or mutable)
    }

    private fun read(path: String): String? = runCatching { File(path).readText() }.getOrNull()
}

/** Чистая логика [SystemInstaller] (JVM-тесты). */
internal object SystemInstallPolicy {

    enum class Lock(val title: String) { OPEN("снят"), CLOSED("действует"), UNKNOWN("не прочитан") }

    /** Порядок как в `evo-installallow-apply.sh`. */
    val CONFIGS = listOf("/vendor/etc/data/install_config.json", "/vendor/etc/data/ts_install_config.json")
    const val PENDING = "PENDING_USER_ACTION"
    const val CLOSED_TEXT = "системный установщик не поможет: прошивка запрещает установку, а снять запрет EvoDeck может только через ADB"

    fun closedText(adb: Boolean): String = if (!adb) CLOSED_TEXT else
        "прошивка запрещает установку; включите «Установка APK (неизвестные источники)» и повторите"

    private val ENABLED = Regex("\"installEnabled\"\\s*:\\s*(true|false)")

    /** [configs] — содержимое [CONFIGS], null — не прочитан. Конфиг не читается — судим по подмене в [mounts]. */
    fun lock(configs: List<String?>, mounts: String?): Lock {
        val value = configs.firstNotNullOfOrNull { c -> c?.let { ENABLED.find(it)?.groupValues?.get(1) } }
        return when {
            value == "true" -> Lock.OPEN
            value == "false" -> Lock.CLOSED
            mounts != null && mounts.contains(" ${CONFIGS[0]} ") -> Lock.OPEN
            else -> Lock.UNKNOWN
        }
    }

    /** null — установлено. [name] = null — итог не пришёл за срок; [asked] — подтверждение запрашивалось. */
    fun problem(name: String?, message: String, asked: Boolean): String? = when (name) {
        "SUCCESS" -> null
        null -> if (asked) "установка не подтверждена на экране за 3 минуты или запрещена прошивкой"
        else "системный установщик не ответил за 3 минуты"
        "ABORTED" -> "установка отменена"
        "BLOCKED" -> "прошивка заблокировала установку"
        else -> "системный установщик: $name${message.trim().take(120).let { if (it.isEmpty()) "" else " ($it)" }}"
    }

    /** Стоит не то, что ставили: null — всё совпало. */
    fun mismatch(expected: InstallVerifier.ApkInfo, versionCode: Long, signer: String?): String? = when {
        versionCode != expected.versionCode -> "установка не подтверждена: стоит версия $versionCode, ставили ${expected.versionCode}"
        signer != null && signer != expected.signer -> "установка не подтверждена: подпись не совпадает с APK"
        else -> null
    }

    /** Отказ не из-за самого APK: повтор возможен без новой загрузки. */
    fun apkIsFine(name: String?): Boolean = name == null || name in setOf("ABORTED", "BLOCKED", "STORAGE", "TIMEOUT")
}
