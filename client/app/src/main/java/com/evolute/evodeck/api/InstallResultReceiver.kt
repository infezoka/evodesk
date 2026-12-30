package com.evolute.evodeck.api

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import org.json.JSONObject
import java.io.File

/**
 * Результат установки APK через PackageInstaller.
 *
 * PackageInstaller шлёт broadcast по явному PendingIntent из root-процесса EvoInstall.
 * Принимаем его в обычном app-процессе (system_server не может вызывать binder в
 * su-домен) и пишем JSON в filesDir/install-result-<session>.json, который читает
 * EvoInstall. При STATUS_PENDING_USER_ACTION показываем системное подтверждение.
 *
 * Приёмник не экспортирован: PendingIntent создан процессом uid 0, а system_server
 * (uid 1000) и root проходят проверку exported — чужие приложения сюда слать не могут.
 */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val session = intent.getIntExtra(EXTRA_SESSION, -1)
        if (!InstallResultPolicy.sessionValid(session)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
        val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME) ?: ""
        val legacy = intent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", 0)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = runCatching { intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) }.getOrNull()
            safeConfirmIntent(context, confirm)?.let { safe ->
                runCatching { context.startActivity(safe) }
            }
        }
        val name = when (status) {
            PackageInstaller.STATUS_SUCCESS -> "SUCCESS"
            PackageInstaller.STATUS_FAILURE -> "FAILURE"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "BLOCKED"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "ABORTED"
            PackageInstaller.STATUS_FAILURE_INVALID -> "INVALID"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "CONFLICT"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "STORAGE"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "INCOMPATIBLE"
            PackageInstaller.STATUS_FAILURE_TIMEOUT -> "TIMEOUT"
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "PENDING_USER_ACTION"
            else -> "UNKNOWN"
        }
        val json = JSONObject()
            .put("status", status)
            .put("name", name)
            .put("message", message.take(1000))
            .put("pkg", pkg.take(256))
            .put("legacy", legacy)
            .put("nonce", (intent.getStringExtra("evo_nonce") ?: "").take(64))
        runCatching {
            val file = File(context.filesDir, "install-result-$session.json")
            val tmp = File(context.filesDir, "install-result-$session.json.tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
        }
    }

    /**
     * Подтверждение установки запускаем только как явный intent на СИСТЕМНЫЙ установщик:
     * action из [InstallResultPolicy.CONFIRM_ACTIONS], activity резолвится в системное
     * приложение; FLAG_GRANT_* (доступ к чужим URI) снимаются. Иначе — null, не запускаем.
     */
    private fun safeConfirmIntent(context: Context, confirm: Intent?): Intent? {
        if (confirm == null || !InstallResultPolicy.actionAllowed(confirm.action)) return null
        val pm = context.packageManager
        val ri = runCatching { pm.resolveActivity(confirm, PackageManager.MATCH_DEFAULT_ONLY) }.getOrNull()
        val ai = ri?.activityInfo ?: return null
        val system = (ai.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
        if (!system) return null
        return Intent(confirm)
            .setComponent(ComponentName(ai.packageName, ai.name))
            .setFlags(InstallResultPolicy.sanitizeFlags(confirm.flags) or Intent.FLAG_ACTIVITY_NEW_TASK)
            .also { it.clipData = null }
    }

    private companion object {
        const val EXTRA_SESSION = "evo_session"
    }
}

/** Чистые проверки [InstallResultReceiver] (JVM-тесты). */
internal object InstallResultPolicy {
    /** id сессий PackageInstaller — положительные int; 0/отрицательные/огромные — мусор. */
    const val MAX_SESSION = Int.MAX_VALUE - 1

    fun sessionValid(session: Int): Boolean = session in 1..MAX_SESSION

    /** Действия системного подтверждения установки (PackageInstaller.ACTION_CONFIRM_*). */
    val CONFIRM_ACTIONS = setOf(
        "android.content.pm.action.CONFIRM_INSTALL",
        "android.content.pm.action.CONFIRM_PERMISSIONS",
        "android.content.pm.action.CONFIRM_PRE_APPROVAL"
    )

    fun actionAllowed(action: String?): Boolean = action != null && action in CONFIRM_ACTIONS

    /** FLAG_GRANT_READ/WRITE/PERSISTABLE/PREFIX_URI_PERMISSION — снимаем. */
    private const val GRANT_MASK = 0x00000001 or 0x00000002 or 0x00000040 or 0x00000080

    fun sanitizeFlags(flags: Int): Int = flags and GRANT_MASK.inv()
}
