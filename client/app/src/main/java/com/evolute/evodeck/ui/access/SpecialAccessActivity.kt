package com.evolute.evodeck.ui.access

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.InstallAllowBridge
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.perm.PermissionManager
import kotlin.concurrent.thread

/**
 * Какой доступ просит приложение: чистая часть [SpecialAccessActivity] (JVM-тесты).
 * [op] — ключ пункта в плане [PermissionManager]: выдаём только его.
 */
enum class SpecialAccess(
    val op: String,
    val actions: Set<String>,
    val question: String,
    private val wants: String,
    private val granted: String,
    val notRequested: String
) {
    ALL_FILES(
        "MANAGE_EXTERNAL_STORAGE",
        setOf("android.settings.MANAGE_APP_ALL_FILES_ACCESS_PERMISSION", "android.settings.MANAGE_ALL_FILES_ACCESS_PERMISSION"),
        "Разрешить доступ ко всем файлам?",
        "хочет читать, менять и удалять любые файлы во внутренней памяти и на флешках.",
        "доступ ко всем файлам разрешён",
        "Приложение не запрашивает доступ ко всем файлам"
    ),
    INSTALL_APPS(
        "REQUEST_INSTALL_PACKAGES",
        setOf("android.settings.MANAGE_UNKNOWN_APP_SOURCES"),
        "Разрешить установку приложений?",
        "хочет устанавливать другие приложения. Каждую установку всё равно нужно подтверждать.",
        "установка приложений разрешена",
        "Приложение не запрашивает установку других приложений"
    );

    /**
     * [installOff] — тумблер «Установка APK (неизвестные источники)» выключен: доступ есть, а установщик откажет.
     * [forItself] — см. [Companion.asksForItself].
     */
    fun message(label: String, pkg: String, installOff: Boolean, forItself: Boolean = true): String = buildString {
        append("«").append(label).append("» ").append(wants).append("\n\nПакет: ").append(pkg)
        if (this@SpecialAccess == INSTALL_APPS) {
            append("\n\nAndroid при этом закроет приложение").append(if (forItself) ", EvoDeck откроет его снова." else ".")
            if (installOff) append("\n\n").append(INSTALL_OFF)
        }
        append("\n\nВернуть как было: «Разрешения приложениям» → «Отозвать».")
    }

    fun isGranted(r: PermissionManager.Report): Boolean =
        r.items.firstOrNull { it.key == op }?.state == PermissionManager.State.GRANTED

    /**
     * Открыть приложение заново. Смена доступа к установке закрывает его процесс, а экран под нашим прозрачным окном
     * состояния не сохранил, и Android его выбрасывает. Доступ уже был — ничего не менялось, приложение живо.
     */
    fun reopens(r: PermissionManager.Report, forItself: Boolean): Boolean =
        this == INSTALL_APPS && forItself && isGranted(r) && r.items.none { it.key == op && it.already }

    fun done(label: String, r: PermissionManager.Report, installOff: Boolean): String = when {
        !isGranted(r) -> "$label: не удалось — " +
            r.items.firstOrNull { it.key == op }?.detail.orEmpty().ifEmpty { "состояние не подтверждено" }
        this == INSTALL_APPS && installOff -> "$label: $granted. $INSTALL_OFF"
        else -> "$label: $granted"
    }

    companion object {
        const val INSTALL_OFF = "Штатный установщик откажет, пока в EvoDeck выключена «Установка APK (неизвестные источники)»."
        const val NO_PACKAGE = "Не видно, какое приложение просит доступ. Выдать его можно в «Разрешения приложениям»."

        /** Приложение просит за себя. Иначе спрашивает штатный установщик: он ждёт ответа и продолжит сам. */
        fun asksForItself(caller: String?, pkg: String): Boolean = caller == null || caller == pkg

        fun of(action: String?): SpecialAccess? = entries.firstOrNull { action in it.actions }

        /**
         * Кому выдавать. Пакет из запроса важнее; в запросе без пакета — тот, кто открыл экран:
         * [caller] и [referrerHost] называет сама система. null — непонятно кому, не выдаём.
         */
        fun pkgFrom(scheme: String?, part: String?, caller: String?, referrerHost: String?, self: String): String? =
            if (scheme != null) OverlayAccess.pkgFrom(scheme, part, self)
            else OverlayAccess.pkgFrom("package", caller ?: referrerHost, self)
    }
}

/**
 * Экраны «Доступ ко всем файлам» и «Установка неизвестных приложений», которых нет в настройках F515
 * (docs/THIRD-PARTY-COMPAT.md). Устроен как [OverlayAccessActivity]: открыть может любое приложение, поэтому
 * здесь только вопрос; доступ получает один названный пакет, по кнопке и если сам объявил разрешение.
 *
 * Штатный установщик ждёт `RESULT_OK`: без него он закроется, даже если доступ выдан.
 * Тумблер установки из неизвестных источников ([InstallAllowBridge]) экран не включает, только напоминает о нём.
 */
class SpecialAccessActivity : Activity() {

    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val access = SpecialAccess.of(intent?.action)
        if (access == null) {
            finish()
            return
        }
        val pkg = SpecialAccess.pkgFrom(
            intent.data?.scheme, intent.data?.schemeSpecificPart, callingPackage, systemReferrer(), packageName
        )
        if (pkg == null) return refuse(SpecialAccess.NO_PACKAGE)
        val label = runCatching {
            packageManager.getApplicationInfo(pkg, 0).loadLabel(packageManager).toString()
        }.getOrNull()
        val declared = runCatching {
            PermissionManager.plan(this, pkg).any { it.key == access.op && it.state != PermissionManager.State.SKIPPED }
        }.getOrDefault(false)
        if (label == null || !declared) return refuse(access.notRequested)

        val installOff = !InstallAllowBridge.isEnabled(this)
        val forItself = SpecialAccess.asksForItself(callingPackage, pkg)
        dialog = AlertDialog.Builder(this)
            .setTitle(access.question)
            .setMessage(access.message(label, pkg, installOff, forItself))
            .setPositiveButton("Разрешить") { _, _ -> grant(access, pkg, label, installOff, forItself) }
            .setNegativeButton("Не разрешать") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun refuse(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        finish()
    }

    /** Кто открыл экран — со слов системы: подписи отправителя (`EXTRA_REFERRER*`) убираем, их пишет он сам. */
    private fun systemReferrer(): String? = runCatching {
        intent.removeExtra(Intent.EXTRA_REFERRER)
        intent.removeExtra(Intent.EXTRA_REFERRER_NAME)
        referrer?.takeIf { it.scheme == "android-app" }?.host
    }.getOrNull()

    /** Ждём итога и только потом закрываемся: приложение перечитывает доступ при возврате на экран. */
    private fun grant(access: SpecialAccess, pkg: String, label: String, installOff: Boolean, forItself: Boolean) {
        val app = applicationContext
        Toast.makeText(app, "$label: выдаю доступ…", Toast.LENGTH_SHORT).show()
        thread(name = "evodeck-special-access") {
            val shell = AdbShell(app)
            var ok = false
            var reopen = false
            val text = try {
                val r = PermissionManager.grant(app, shell.ensureAdb(), pkg, only = setOf(access.op))
                Journal.line(PermissionManager.journalLine(access.op, r))
                ok = access.isGranted(r)
                reopen = access.reopens(r, forItself)
                access.done(label, r, installOff)
            } catch (t: Throwable) {
                Journal.err("Разрешения", t)
                "$label: не удалось — ${t.message ?: t.javaClass.simpleName}"
            } finally {
                runCatching { shell.close() }
            }
            // Система закрывает процесс чуть позже ответа appops: раньше времени открытое приложение она бы тоже закрыла.
            if (reopen) Thread.sleep(REOPEN_DELAY_MS)
            runOnUiThread {
                if (ok) setResult(RESULT_OK)
                Toast.makeText(app, text, Toast.LENGTH_LONG).show()
                if (reopen) reopen(pkg)
                finish()
            }
        }
    }

    /** CLEAR_TASK: в задаче приложения остался только этот экран, без флага Android показал бы её, а не само приложение. */
    private fun reopen(pkg: String) {
        runCatching {
            packageManager.getLaunchIntentForPackage(pkg)?.let {
                startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            }
        }.onFailure { Journal.err("Разрешения", it) }
    }

    private companion object {
        const val REOPEN_DELAY_MS = 1000L
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }
}
