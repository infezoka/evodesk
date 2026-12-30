package com.evolute.evodeck.ui.sound

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.pm.PackageManager
import android.os.Build
import android.util.TypedValue
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.evolute.evodeck.core.AdbShell
import com.evolute.evodeck.core.perm.SelfGrant
import com.evolute.evodeck.core.voice.VoiceConfig
import com.evolute.evodeck.core.voice.asr.AsrModel
import com.evolute.evodeck.core.voice.own.OwnVoice
import com.evolute.evodeck.core.voice.own.OwnVoiceSettings
import com.evolute.evodeck.core.voice.own.OwnVoiceStore
import com.evolute.evodeck.core.wheel.WheelKeyService
import com.evolute.evodeck.core.wheel.WheelVoice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/** «Голос EvoDeck»: модель, микрофон, музыка, адреса, разрешение открывать и диагностика (docs/VOICE-OWN.md). */
class OwnVoiceDialog(private val a: Activity, private val pickApp: ((String) -> Unit) -> Unit) {

    private val d = a.resources.displayMetrics.density
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val box = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }

    private fun dp(v: Int) = (v * d).toInt()
    private fun say(s: String) = Toast.makeText(a, s, Toast.LENGTH_LONG).show()
    private fun settings() = OwnVoiceStore.load(a)

    fun show() {
        box.setPadding(dp(20), dp(8), dp(20), dp(8))
        AsrModel.refresh(a)
        // Ход установки модели виден сразу, без повторного входа.
        scope.launch { AsrModel.state.collect { fill() } }
        AlertDialog.Builder(a).setTitle("Голос EvoDeck").setView(ScrollView(a).apply { addView(box) })
            .setPositiveButton("Проверить") { _, _ -> OwnVoice.press(a) }
            .setNegativeButton("Закрыть", null)
            .setOnDismissListener { scope.cancel() }
            .show()
    }

    private fun row(title: String, value: String, tap: (() -> Unit)? = null) = box.addView(TextView(a).apply {
        text = if (value.isEmpty()) title else "$title\n$value"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        setPadding(0, dp(12), 0, dp(12))
        if (tap == null) alpha = 0.75f else {
            minHeight = dp(56)
            setOnClickListener { tap() }
        }
    })

    private fun fill() {
        box.removeAllViews()
        val s = settings()
        row("Кнопка 231", if (WheelVoice.target(a) == WheelVoice.TARGET_BRIDGE) "голос EvoDeck. Нажать, чтобы сменить: «Машина» → «Куда голос с руля»"
            else "сейчас: ${WheelVoice.configuredLabel(a)}. Нажмите, чтобы отдать кнопку голосу EvoDeck") {
            if (WheelVoice.target(a) != WheelVoice.TARGET_BRIDGE) {
                WheelKeyService.setVoiceTarget(a, WheelVoice.TARGET_BRIDGE)
                fill()
            }
        }
        model()
        val mic = a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        row("Микрофон", if (mic) "доступ есть" else "доступа нет — нажмите, чтобы выдать") { if (!mic) grantMic() }
        row("Музыка", OwnVoiceStore.musicLabel(a, s.music)) { music() }
        row("Адрес дома", s.home.ifBlank { "не задан — ищу закладку «Дом» в Навигаторе" }) { address("Адрес дома", s.home) { v -> settings().copy(home = v) } }
        row("Адрес работы", s.work.ifBlank { "не задан — ищу закладку «Работа» в Навигаторе" }) { address("Адрес работы", s.work) { v -> settings().copy(work = v) } }
        toggle(
            "Открывать окна, люк и шторку голосом", "Только на P, при скорости 0 и после вопроса «Точно открыть?». То же разрешение действует для Home Assistant",
            VoiceConfig.load(a).allowOpen
        ) { VoiceConfig.save(a, VoiceConfig.load(a).copy(allowOpen = it)) }
        toggle(
            "Записать в журнал ${OwnVoiceSettings.DEBUG_PHRASES} фраз для отладки", if (s.debugPhrases > 0) "осталось ${s.debugPhrases}" else "Обычно фразы в журнал не попадают. Звук не пишется никогда",
            s.debugPhrases > 0
        ) { OwnVoiceStore.save(a, settings().copy(debugPhrases = if (it) OwnVoiceSettings.DEBUG_PHRASES else 0)) }
        row("Состояние", OwnVoice.diagnostics(a).joinToString("\n") { "${it.first}: ${it.second}" })
    }

    private fun model() {
        val size = "${AsrModel.ZIP_BYTES / 1024 / 1024} МБ"
        when (val m = AsrModel.state.value) {
            AsrModel.State.Ready -> row("Модель распознавания", "установлена. Нажмите, чтобы удалить") {
                AlertDialog.Builder(a).setMessage("Удалить модель? Голос EvoDeck перестанет работать, пока её не скачать снова.")
                    .setPositiveButton("Удалить") { _, _ -> if (!AsrModel.remove(a)) say("Модель сейчас занята") }
                    .setNegativeButton("Отмена", null).show()
            }
            is AsrModel.State.Busy -> row("Модель распознавания", "${m.text}. Нажмите, чтобы отменить") { AsrModel.cancel() }
            is AsrModel.State.Failed -> row("Скачать модель, $size", "не вышло: ${m.reason}") { AsrModel.install(a) }
            AsrModel.State.Missing -> row("Скачать модель, $size", "Один раз, с сайта alphacephei.com. Дальше интернет для распознавания не нужен") { AsrModel.install(a) }
        }
    }

    private fun toggle(title: String, hint: String, on: Boolean, set: (Boolean) -> Unit) {
        box.addView(Switch(a).apply {
            text = title
            isChecked = on
            minHeight = dp(56)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setOnCheckedChangeListener { _, v -> set(v) }
        })
        row(hint, "")
    }

    private fun music() {
        val values = listOf(OwnVoiceSettings.MUSIC_YANDEX, OwnVoiceSettings.MUSIC_NAVI, "")
        val now = settings().music
        val at = values.indexOf(now).let { if (it < 0) 2 else it }
        val other = if (at == 2) "Другое: ${OwnVoiceStore.musicLabel(a, now)}" else "Другое приложение…"
        AlertDialog.Builder(a).setTitle("Где включать музыку")
            .setSingleChoiceItems(arrayOf("Яндекс Музыка", "Яндекс Навигатор", other), at) { dialog, i ->
                dialog.dismiss()
                fun save(v: String) {
                    OwnVoiceStore.save(a, settings().copy(music = v))
                    fill()
                }
                if (i < 2) save(values[i]) else pickApp(::save)
            }.setNegativeButton("Отмена", null).show()
    }

    private fun address(title: String, value: String, change: (String) -> OwnVoiceSettings) {
        val field = EditText(a).apply {
            hint = "Тверь, улица Ленина, 5 или 56.8587, 35.9176"
            setText(value)
        }
        AlertDialog.Builder(a).setTitle(title).setView(field)
            .setPositiveButton("Сохранить") { _, _ ->
                OwnVoiceStore.save(a, change(field.text.toString()))
                fill()
            }.setNegativeButton("Отмена", null).show()
    }

    /** На F515 системный запрос может не показаться, поэтому сразу выдаём себе через root ADB, как остальные права. */
    private fun grantMic() {
        say("Выдаю доступ к микрофону…")
        thread(name = "evodeck-voice-grant") {
            val app = a.applicationContext
            runCatching {
                val shell = AdbShell(app)
                try {
                    SelfGrant.run(app, shell.ensureAdb(), "voice", force = true)
                } finally {
                    runCatching { shell.close() }
                }
            }
            a.runOnUiThread {
                if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) say("Доступ к микрофону выдан")
                else if (Build.VERSION.SDK_INT >= 23) a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 231)
                if (!a.isDestroyed) fill()
            }
        }
    }
}
