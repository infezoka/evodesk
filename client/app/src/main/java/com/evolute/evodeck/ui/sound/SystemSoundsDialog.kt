package com.evolute.evodeck.ui.sound

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.evolute.evodeck.core.CarVoiceBridge
import com.evolute.evodeck.core.MuteVoiceBridge
import com.evolute.evodeck.core.MuteVoicePlan
import com.evolute.evodeck.core.SystemSounds
import com.evolute.evodeck.core.VoiceReturn
import com.evolute.evodeck.core.VolumeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * «Громкость системных звуков»: строки — по ответу прошивки ([SystemSounds.rows]). Открытие только читает;
 * пишем по нажатию, показываем то, что вернула машина. [voiceReturn] — «Вернуть звук ассистента»: итог показывает своё окно.
 */
class SystemSoundsDialog(private val activity: ComponentActivity, private val voiceReturn: () -> Unit) {

    private val density = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()

    private val list = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(8))
    }
    private val status = text(15f, MUTED)
    private lateinit var dialog: AlertDialog
    private var rows: List<SystemSounds.Row> = emptyList()
    private var busy = false

    private fun text(size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun show() {
        dialog = AlertDialog.Builder(activity)
            .setTitle("Громкость системных звуков")
            .setView(ScrollView(activity).apply { addView(list) })
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Вернуть как было", null)
            .create()
        dialog.setOnShowListener {
            // Свой обработчик: стандартный закрыл бы окно до результата.
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { restore() }
            render()
            reload("Читаю настройки машины…")
        }
        dialog.show()
    }

    private fun reload(message: String) = work(message) {
        val (snapshot, error) = withContext(Dispatchers.IO) { VolumeBridge.list(activity) }
        if (snapshot != null) rows = SystemSounds.rows(snapshot)
        error
    }

    /** Одна операция за раз; [block] возвращает текст ошибки или null. */
    private fun work(message: String, block: suspend () -> String?) {
        if (busy) return
        busy = true
        status.text = message
        render()
        activity.lifecycleScope.launch {
            val error = try {
                block()
            } finally {
                busy = false
            }
            status.text = error ?: ""
            if (dialog.isShowing) render()
        }
    }

    private fun change(row: SystemSounds.Row, value: Int) = work("${row.title}…") {
        if (!SystemSounds.accepts(row, value)) return@work "${row.title}: значение вне диапазона"
        val w = withContext(Dispatchers.IO) { VolumeBridge.set(activity, row.key, value, row.value) }
        w.value?.let { v -> rows = rows.map { if (it.key == row.key) it.copy(value = v) else it } }
        w.error?.let { "${row.title}: $it" }
    }

    private fun restore() {
        if (busy) return
        val names = rows.associate { it.key to it.title }
        work("Возвращаю…") {
            val failed = withContext(Dispatchers.IO) { VolumeBridge.restore(activity) }
            val (snapshot, error) = withContext(Dispatchers.IO) { VolumeBridge.list(activity) }
            if (snapshot != null) rows = SystemSounds.rows(snapshot)
            if (failed.isEmpty()) error else "Не вернулось: ${failed.joinToString { names[it] ?: it }}"
        }
    }

    private fun render() {
        list.removeAllViews()
        rows.forEach { list.addView(rowView(it)) }
        list.addView(status)
        list.addView(text(15f, FG).apply {
            setPadding(0, dp(10), 0, dp(6))
            text = MuteVoicePlan.describe(MuteVoiceBridge.want(activity)).replaceFirstChar { it.uppercase() } + ".\n" +
                (if (!CarVoiceBridge.isEnabled(activity)) "Подсказки машины звучат." else "Подсказки машины: отмеченные в списке заглушены" +
                    CarVoiceBridge.safetyMuted(activity).let { if (it > 0) ", в том числе предупреждений безопасности: $it." else ", предупреждения безопасности звучат." })
        })
        list.addView(button("Подсказки машины: что глушить…", "Выбрать голосовые подсказки машины", true, 420) {
            activity.startActivity(Intent(activity, CarVoiceActivity::class.java))
        })
        list.addView(button("${VoiceReturn.TITLE}…", "Выключить всё глушение голоса", !busy, 420) {
            dialog.dismiss()
            voiceReturn()
        })
        if (rows.isNotEmpty()) {
            list.addView(text(14f, MUTED).apply {
                setPadding(0, dp(10), 0, 0)
                text = "Значения подтверждает машина. Громкость музыки и голоса здесь не меняется. " +
                    "Звук для пешеходов (AVAS) — отдельный тумблер в этом же разделе."
            })
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled =
            !busy && rows.isNotEmpty() && VolumeBridge.originals(activity).isNotEmpty()
    }

    private fun rowView(row: SystemSounds.Row): View {
        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(19f, if (row.available) FG else MUTED).apply { text = row.title })
            (row.reason?.let { "Недоступно: $it" } ?: row.note)?.let { n -> addView(text(14f, MUTED).apply { text = n }) }
        }
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(68)
            addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        if (!row.available) return line
        if (row.kind == SystemSounds.Kind.SWITCH) {
            line.addView(button(SystemSounds.label(row), "${row.title}: ${SystemSounds.label(row)}", !busy, 132) {
                change(row, if (row.value == 0) 1 else 0)
            })
            return line
        }
        val down = SystemSounds.next(row, -1)
        val up = SystemSounds.next(row, +1)
        line.addView(button("−", "${row.title}: тише", !busy && down != null) { down?.let { change(row, it) } })
        line.addView(text(19f, FG, bold = true).apply {
            text = SystemSounds.label(row)
            gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(dp(104), LinearLayout.LayoutParams.WRAP_CONTENT))
        line.addView(button("+", "${row.title}: громче", !busy && up != null) { up?.let { change(row, it) } })
        return line
    }

    private fun button(label: String, description: String, enabled: Boolean, width: Int = 68, onClick: () -> Unit) =
        Button(activity).apply {
            text = label
            textSize = 20f
            isAllCaps = false
            contentDescription = description
            isEnabled = enabled
            layoutParams = LinearLayout.LayoutParams(dp(width), dp(60))
            setOnClickListener { onClick() }
        }

    private companion object {
        const val FG = 0xFFE0E6F0.toInt()
        const val MUTED = 0xFF9AA6BD.toInt()
    }
}
