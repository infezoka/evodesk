package com.evolute.evodeck.ui.access

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.Toast
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.Journal
import com.evolute.evodeck.core.perm.PermExec
import com.evolute.evodeck.core.perm.PermissionManager
import kotlin.concurrent.thread

/** Чистая часть [OverlayAccessActivity] (JVM-тесты). */
object OverlayAccess {
    const val OP = "SYSTEM_ALERT_WINDOW"

    /** Пакет из `package:<имя>`; null — нет, недопустимое имя или сам EvoDeck. */
    fun pkgFrom(scheme: String?, part: String?, self: String): String? {
        if (scheme != "package") return null
        val pkg = part.orEmpty().trim()
        return pkg.takeIf { it.isNotEmpty() && it != self && PermExec.safeToken(it) }
    }

    fun message(label: String, pkg: String): String =
        "«$label» хочет показывать своё окно поверх других приложений.\n\nПакет: $pkg\n\n" +
            "Вернуть как было: «Разрешения приложениям» → «Отозвать»."

    fun done(label: String, r: PermissionManager.Report): String {
        val item = r.items.firstOrNull { it.key == OP }
        return if (item?.state == PermissionManager.State.GRANTED) "$label: окна поверх других разрешены"
        else "$label: не удалось — ${item?.detail.orEmpty().ifEmpty { "состояние не подтверждено" }}"
    }
}

/**
 * Экран `android.settings.action.MANAGE_OVERLAY_PERMISSION`, которого нет в настройках F515
 * (docs/THIRD-PARTY-COMPAT.md): без него тумблер «окно поверх других» в сторонних приложениях
 * уводит в карточку приложения, где такого доступа нет.
 *
 * Открыть его может любое приложение, поэтому здесь только вопрос: доступ выдаётся по кнопке
 * «Разрешить», одному названному пакету и только если тот сам объявил это разрешение.
 */
class OverlayAccessActivity : Activity() {

    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pkg = OverlayAccess.pkgFrom(intent?.data?.scheme, intent?.data?.schemeSpecificPart, packageName)
        val label = pkg?.let { p ->
            runCatching { packageManager.getApplicationInfo(p, 0).loadLabel(packageManager).toString() }.getOrNull()
        }
        val declared = pkg != null && runCatching {
            PermissionManager.plan(this, pkg).any { it.key == OverlayAccess.OP }
        }.getOrDefault(false)
        if (pkg == null || label == null || !declared) {
            Toast.makeText(this, "Приложение не запрашивает окна поверх других", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        dialog = AlertDialog.Builder(this)
            .setTitle("Разрешить окна поверх других?")
            .setMessage(OverlayAccess.message(label, pkg))
            .setPositiveButton("Разрешить") { _, _ -> grant(pkg, label) }
            .setNegativeButton("Не разрешать") { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    /** Ждём итога и только потом закрываемся: приложение перечитывает доступ при возврате на экран. */
    private fun grant(pkg: String, label: String) {
        val app = applicationContext
        Toast.makeText(app, "$label: выдаю доступ…", Toast.LENGTH_SHORT).show()
        thread(name = "evodeck-overlay-access") {
            val shell = AdbShell(app)
            val text = try {
                val r = PermissionManager.grant(app, shell.ensureAdb(), pkg, only = setOf(OverlayAccess.OP))
                Journal.line(PermissionManager.journalLine("окна поверх других", r))
                OverlayAccess.done(label, r)
            } catch (t: Throwable) {
                Journal.err("Разрешения", t)
                "$label: не удалось — ${t.message ?: t.javaClass.simpleName}"
            } finally {
                runCatching { shell.close() }
            }
            runOnUiThread {
                Toast.makeText(app, text, Toast.LENGTH_LONG).show()
                finish()
            }
        }
    }

    override fun onDestroy() {
        dialog?.dismiss()
        dialog = null
        super.onDestroy()
    }
}
