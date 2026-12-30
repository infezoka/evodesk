package com.evolute.fogbrake

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.evolute.fogbrake.engine.FogBrakeSettings
import com.evolute.fogbrake.engine.FogMode
import com.evolute.fogbrake.engine.FogState
import com.evolute.fogbrake.engine.FogStatusKind
import com.evolute.fogbrake.engine.RegenSlider
import java.io.File
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var master: Switch
    private lateinit var autostart: Switch
    private lateinit var steady: RadioButton
    private lateinit var blink: RadioButton
    private lateinit var status: TextView
    private lateinit var lampIcon: TextView
    private lateinit var bigStatus: TextView
    private lateinit var liveStatus: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var uiReady = false
    private var syncing = false

    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Integrity.check(this)) {
            AlertDialog.Builder(this)
                .setTitle("Изменённая сборка")
                .setMessage("Подпись приложения не совпадает с официальной. Установите официальный APK.")
                .setPositiveButton("Закрыть") { _, _ -> finish() }
                .setCancelable(false)
                .show()
            return
        }
        settings = Settings(this)
        cleanupUpdateCache()
        FogBrakeEngine.attach(this)
        if (settings.eulaAccepted && !settings.get().master) FogBrakeEngine.warmUp(this)
        if (!settings.eulaAccepted) showEula() else buildUi()
    }

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) handler.post(ticker)
        if (::master.isInitialized) {
            val on = settings.get().master
            syncing = true
            master.isChecked = on
            master.text = if (on) "Автоматика включена" else "Автоматика выключена"
            syncing = false
        }
        if (::autostart.isInitialized) autostart.isChecked = settings.autostart
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(BG)
        }

        root.addView(title("FogBrake"))
        root.addView(text("Версия ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", MUTED, 12f))
        root.addView(text(
            "Задние ПТФ как дополнительный сигнал торможения. " +
                "Это не штатные стоп-сигналы: используйте только как временную меру.",
            MUTED, 13f
        ))
        root.addView(text(
            "Автоматика включается только при фактической рекуперации, не при нажатой педали " +
                "и не при заряде ВВБ выше 95%. Если ПТФ включены вручную, приложение их не трогает.",
            MUTED, 13f
        ))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = cardBg()
        }
        lampIcon = TextView(this).apply {
            text = "☀"
            textSize = 30f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }
        card.addView(lampIcon)
        val cardCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
        }
        bigStatus = TextView(this).apply {
            textSize = 21f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(FG)
        }
        liveStatus = TextView(this).apply {
            textSize = 12f
            setTextColor(MUTED)
            setPadding(0, dp(4), 0, 0)
            maxLines = 2
        }
        cardCol.addView(bigStatus)
        cardCol.addView(liveStatus)
        card.addView(
            cardCol,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(
            card,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        )

        if (evoDeckInstalled()) {
            root.addView(banner(
                "EvoDeck уже умеет этот функционал. Чтобы приложения не спорили за лампу, " +
                    "FogBrake можно удалить и включить «Стоп-сигнал из задних ПТФ» в EvoDeck."
            ))
            root.addView(button("Открыть EvoDeck") { openEvoDeck() })
            root.addView(button("Удалить FogBrake") { uninstallSelf() })
        }

        master = Switch(this).apply {
            isChecked = settings.get().master
            text = if (isChecked) "Автоматика включена" else "Автоматика выключена"
            setTextColor(FG)
            setPadding(0, dp(12), 0, dp(4))
            setOnCheckedChangeListener { _, checked ->
                text = if (checked) "Автоматика включена" else "Автоматика выключена"
                if (uiReady && !syncing) save()
            }
        }
        root.addView(master)

        autostart = Switch(this).apply {
            text = "Автозапуск после ребута"
            isChecked = settings.autostart
            setTextColor(FG)
            setPadding(0, dp(8), 0, dp(2))
            setOnCheckedChangeListener { _, checked -> settings.autostart = checked }
        }
        root.addView(autostart)
        root.addView(text("Поднять автоматику с сохранёнными настройками", MUTED, 12f))

        root.addView(text("Режим", MUTED, 13f))
        val group = RadioGroup(this)
        steady = RadioButton(this).apply {
            id = 1
            text = "Постоянно (рекомендуется)"
            isChecked = settings.get().mode == FogMode.STEADY
            setTextColor(FG)
        }
        blink = RadioButton(this).apply {
            id = 2
            text = "Моргать (заметнее, но может раздражать)"
            isChecked = settings.get().mode == FogMode.BLINK
            setTextColor(FG)
        }
        group.addView(steady)
        group.addView(blink)
        root.addView(group)

        val soc0 = settings.get().maxSocPct
        val socLabel = text(
            "Не включать при заряде ВВБ ≥ ${soc0.toInt()}%",
            MUTED, 13f
        ).apply { setPadding(0, dp(12), 0, dp(2)) }
        root.addView(socLabel)
        val socSeek = SeekBar(this).apply {
            max = 50
            progress = (soc0.toInt() - 50).coerceIn(0, 50)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    socLabel.text = "Не включать при заряде ВВБ ≥ ${progress + 50}%"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val pct = ((sb?.progress ?: 45) + 50).toDouble()
                    val s = settings.get().copy(maxSocPct = pct)
                    settings.set(s)
                    if (uiReady) {
                        if (s.master) FogBrakeEngine.apply(s) else FogBrakeEngine.stop()
                    }
                    toast("Порог ВВБ: ${pct.toInt()}%")
                }
            })
        }
        root.addView(socSeek)
        root.addView(text(
            "По умолчанию 95%. Выше этого заряда автоматика не включает задние ПТФ.",
            MUTED, 11.5f
        ))

        // Контроллер сравнивает рекуперацию в кВт с regenOnKw; раньше ползунок показывал
        // пересчёт regenOnA × 0,36 (1,8 кВт) при фактическом пороге 1,5 кВт.
        val kw0 = RegenSlider.shownKw(settings.get())
        val kwDefault = RegenSlider.shownKw(FogBrakeSettings())
        val kwLabel = text(
            "Порог рекуперации: ${fmt1(kw0)} кВт (${fmt0(RegenSlider.ampsFor(kw0))} А)",
            MUTED, 13f
        ).apply { setPadding(0, dp(12), 0, dp(2)) }
        root.addView(kwLabel)
        val kwSeek = SeekBar(this).apply {
            max = RegenSlider.MAX // 1.0–100.0 кВт с шагом 0.1
            progress = RegenSlider.progressFor(kw0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val kw = RegenSlider.kwFor(progress)
                    kwLabel.text = "Порог рекуперации: ${fmt1(kw)} кВт (${fmt0(RegenSlider.ampsFor(kw))} А)"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val kw = RegenSlider.kwFor(sb?.progress ?: RegenSlider.progressFor(kwDefault))
                    val s = RegenSlider.withThreshold(settings.get(), kw)
                    settings.set(s)
                    if (uiReady) {
                        if (s.master) FogBrakeEngine.apply(s) else FogBrakeEngine.stop()
                    }
                    toast("Порог: ${fmt1(kw)} кВт (${fmt0(RegenSlider.ampsFor(kw))} А)")
                }
            })
        }
        root.addView(kwSeek)
        root.addView(text(
            "1–100 кВт. Чем меньше, тем чувствительнее: ПТФ включаются раньше. " +
                "По умолчанию ${fmt1(kwDefault).replace('.', ',')} кВт " +
                "(${fmt0(RegenSlider.ampsFor(kwDefault))} А).",
            MUTED, 11.5f
        ))

        val sp0 = settings.get().minSpeedKmh
        val spLabel = text(
            if (sp0 <= 1.5) "Включать рекуперацию от: ∞ (без ограничения)"
            else "Включать рекуперацию от: ${fmt0(sp0)} км/ч",
            MUTED, 13f
        ).apply { setPadding(0, dp(12), 0, dp(2)) }
        root.addView(spLabel)
        val spSeek = SeekBar(this).apply {
            // 3..180 км/ч, последняя позиция — ∞ (без ограничения).
            max = 178
            progress = if (sp0 <= 1.5) 178 else (sp0.toInt() - 3).coerceIn(0, 178)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    spLabel.text = if (progress >= 178)
                        "Включать рекуперацию от: ∞ (без ограничения)"
                    else "Включать рекуперацию от: ${progress + 3} км/ч"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val p = sb?.progress ?: 7
                    val infinite = p >= 178
                    val kmh = if (infinite) 1.0 else (p + 3).toDouble()
                    val s = settings.get().copy(minSpeedKmh = kmh)
                    settings.set(s)
                    if (uiReady) {
                        if (s.master) FogBrakeEngine.apply(s) else FogBrakeEngine.stop()
                    }
                    toast(if (infinite) "Порог скорости: ∞" else "Порог скорости: ${fmt0(kmh)} км/ч")
                }
            })
        }
        root.addView(spSeek)
        root.addView(text(
            "3–180 км/ч или ∞ — без ограничения. По умолчанию 10 км/ч.",
            MUTED, 11.5f
        ))

        status = text("", MUTED, 12.5f).apply { setPadding(0, dp(12), 0, dp(12)) }
        root.addView(status)

        root.addView(button("Сохранить и применить") { save() })
        root.addView(button("Вернуть по умолчанию") {
            AlertDialog.Builder(this)
                .setTitle("Сбросить настройки?")
                .setMessage("Пороги, режим и автозапуск вернутся к заводским. Автоматика будет выключена.")
                .setPositiveButton("Сбросить") { _, _ ->
                    val d = FogBrakeSettings()
                    settings.set(d)
                    settings.testPulseSec = 1
                    settings.autostart = true
                    FogBrakeService.stop(this)
                    FogBrakeEngine.stop()
                    toast("Настройки сброшены")
                    buildUi()
                }
                .setNegativeButton("Отмена", null)
                .show()
        })

        val testLabel = text("Тест лампы: ${settings.testPulseSec} с", MUTED, 13f)
        root.addView(testLabel)
        val testSeek = SeekBar(this).apply {
            max = 29
            progress = settings.testPulseSec - 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val sec = progress + 1
                    settings.testPulseSec = sec
                    testLabel.text = "Тест лампы: $sec с"
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        root.addView(testSeek)
        root.addView(button("Тест лампы") {
            val mode = if (blink.isChecked) FogMode.BLINK else FogMode.STEADY
            FogBrakeEngine.testPulse(settings.testPulseSec * 1000L, mode) { msg ->
                runOnUiThread { toast(msg) }
            }
        })
        root.addView(button("Сбросить ошибку") {
            FogBrakeEngine.resetFault()
            toast("Ошибка сброшена")
        })
        root.addView(button("Остановить автоматику") {
            if (master.isChecked) master.isChecked = false else save()
        })

        root.addView(text("Поблагодарить автора", MUTED, 13f).apply {
            setPadding(0, dp(20), 0, 0)
        })
        root.addView(button("Поблагодарить") { openThanks() })
        root.addView(button("Проверить обновление") { checkUpdate(true) })
        root.addView(button("Диагностика") { showDiagnostics() })

        setContentView(ScrollView(this).apply { addView(root) })
        uiReady = true
        if (settings.get().master) FogBrakeService.start(this)
        refresh()
        maybeRequestNotifications()
    }

    private fun cleanupUpdateCache() {
        runCatching {
            cacheDir.listFiles { f -> f.name.startsWith("update-") && f.name.endsWith(".apk") }
                ?.forEach { it.delete() }
        }
    }

    private fun maybeRequestNotifications() {        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
    }

    private fun save() {
        val s: FogBrakeSettings = settings.get().copy(
            master = master.isChecked,
            mode = if (blink.isChecked) FogMode.BLINK else FogMode.STEADY
        )
        settings.set(s)
        if (s.master) {
            FogBrakeService.start(this)
        } else {
            FogBrakeService.stop(this)
            FogBrakeEngine.stop()
        }
        toast(if (s.master) "Автоматика включена" else "Автоматика выключена")
    }

    private fun refresh() {
        val snap = FogBrakeEngine.snapshot.value
        val st = FogBrakeEngine.status.value
        val active = st.kind != FogStatusKind.DISABLED
        val lamp = snap?.fogLamp == true
        val fault = st.kind == FogStatusKind.FAULT || st.kind == FogStatusKind.TRIPPED
        val manual = snap?.userOwned == true
        val test = FogBrakeEngine.test.value
        val color = when {
            test != null -> ACCENT
            fault -> DANGER
            lamp -> OK
            manual -> WARN
            active -> ACCENT
            else -> MUTED
        }
        bigStatus.text = when {
            test != null -> "ПТФ: ТЕСТ"
            fault -> "ПТФ: ОШИБКА"
            lamp -> "ПТФ: ГОРЯТ"
            manual -> "ПТФ: ВРУЧНУЮ"
            active -> "ПТФ: ОЖИДАНИЕ"
            else -> "ПТФ: ВЫКЛ"
        }
        bigStatus.setTextColor(color)
        lampIcon.setTextColor(color)
        lampIcon.background = lampBg(color)
        val autoState = when (st.kind) {
            FogStatusKind.DISABLED -> "выключена"
            FogStatusKind.ARMING -> "ожидание"
            FogStatusKind.ACTIVE_STEADY -> "активна"
            FogStatusKind.ACTIVE_BLINK -> "моргает"
            FogStatusKind.USER_OWNED -> "ручной режим"
            FogStatusKind.FAULT -> "ошибка"
            FogStatusKind.TRIPPED -> "защита"
        }
        liveStatus.text = if (test != null) test else buildString {
            append("Автоматика: ").append(autoState)
            if (st.kind == FogStatusKind.ARMING ||
                st.kind == FogStatusKind.FAULT ||
                st.kind == FogStatusKind.TRIPPED
            ) {
                append(" · ").append(st.detail)
            }
            if (snap != null) {
                append(" · ").append(if (snap.mode == FogMode.BLINK) "моргание" else "постоянно")
                append(" · ").append(snap.speedKmh?.let { "%.0f км/ч".format(it) } ?: "—")
                append(" · ").append(snap.powerKw?.let { "%.1f кВт".format(it) } ?: "—")
                append(" · рекуперация ").append(snap.motorPowerKw?.let { "%.1f кВт".format(it) } ?: "—")
                if (snap.engineRunning) {
                    append(" · ДВС ").append(snap.engineRpm?.let { "%.0f об/мин".format(it) } ?: "—")
                }
                if (snap.motorPowerKw?.let { it <= -0.5 } == true) append(" · рекуперация")
            }
        }

        val b = StringBuilder()
        b.append(st.line).append('\n').append(st.detail)
        if (snap != null) {
            b.append("\n\nСкорость: ").append(snap.speedKmh?.let { fmt0(it) } ?: "—").append(" км/ч")
            b.append("\nМощность ВВБ: ").append(snap.powerKw?.let { fmt1(it) } ?: "—").append(" кВт")
            b.append("\nРекуперация (мотор): ").append(snap.motorPowerKw?.let { fmt1(it) } ?: "—").append(" кВт")
            if (snap.engineRunning) {
                b.append("\nДВС: работает, ").append(snap.engineRpm?.let { fmt0(it) } ?: "—")
                    .append(" об/мин")
                b.append("\nГенератор (ДВС): ").append(snap.generatorPowerKw?.let { fmt1(it) } ?: "—")
                    .append(" кВт")
            } else {
                b.append("\nДВС: выключен")
            }
            b.append("\nЗаряд ВВБ: ").append(snap.soc?.let { fmt0(it) } ?: "—").append(" %")
            b.append("\nПедаль: ").append(when (snap.brake) {
                true -> "нажата"
                false -> "отпущена"
                null -> "—"
            })
            b.append("\nЗадние ПТФ: ").append(when (snap.fogLamp) {
                true -> "горят"
                false -> "выключены"
                null -> "—"
            })
            b.append("\nРежим: ").append(if (snap.mode == FogMode.BLINK) "моргание" else "постоянно")
            if (snap.state == FogState.USER_OWNED) b.append("\n\nПТФ включены вручную — автоматика не вмешивается.")
        }
        status.text = b.toString()
    }

    private fun showEula() {
        val text = """
            Это не штатные стоп-сигналы. Задний противотуманный фонарь ярче, расположен иначе и в ясную погоду может слепить водителей сзади.

            Автоматика включает задние ПТФ при рекуперации и выключает их при нажатии педали, остановке, потере данных или заряде ВВБ выше 95%. Если ПТФ включены вручную, приложение их не трогает.

            Использование может нарушать ПДД и правила освещения. Возможны конфликты со штатной электроникой, разряд АКБ и ошибки BCM. Проверяйте только на закрытой площадке с наблюдателем сзади.

            При включении и выключении будет слышен щелчок реле/BCM — это нормально. В режиме «Моргать» щелчки повторяются. Если щелчки идут без команды, постоянно или с ошибкой — выключите автоматику.

            Задние ПТФ BCM включает только при горящих фарах ближнего света. Поэтому на время поездки автоматика может принудительно включить ближний свет, а когда поездка закончится — вернуть прежний режим освещения. Днём это заметно для окружающих: это обычные фары, а не подсветка. Водитель сам отвечает за соблюдение ПДД по использованию освещения; если он вручную переключит свет, автоматика не будет спорить и оставит выбранный им режим.

            Если автоматика была остановлена аварийно (сбой, перезагрузка ГУ), принудительный ближний может остаться включённым. Проверьте переключатель света и при необходимости верните AUTO сами.

            Вы принимаете все риски и подтверждаете, что используете приложение добровольно. Автор не несёт ответственности за ДТП, штрафы, повреждения автомобиля и последствия использования.

            Нажимая «Принимаю риски», вы соглашаетесь с этими условиями.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Риски и соглашение")
            .setMessage(text)
            .setPositiveButton("Принимаю риски") { _, _ ->
                settings.eulaAccepted = true
                buildUi()
                if (!settings.get().master) FogBrakeEngine.warmUp(this)
                if (::status.isInitialized) handler.post(ticker)
            }
            .setNegativeButton("Закрыть") { _, _ -> finish() }
            .setCancelable(false)
            .show()
    }

    private fun evoDeckInstalled(): Boolean =
        runCatching { packageManager.getPackageInfo("com.evolute.evodeck", 0) }.isSuccess

    private fun openEvoDeck() {
        val i = packageManager.getLaunchIntentForPackage("com.evolute.evodeck")
        if (i == null) {
            toast("EvoDeck не найден")
            return
        }
        runCatching { startActivity(i) }.onFailure { toast("Не удалось открыть EvoDeck: ${it.message}") }
    }

    private fun uninstallSelf() {
        runCatching {
            startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$packageName")))
        }.onFailure { toast("Не удалось открыть удаление: ${it.message}") }
    }

    private fun checkUpdate(manual: Boolean) {
        if (manual) toast("Проверяю обновление…")
        Thread {
            val info = runCatching { UpdateChecker.latest() }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (info == null) {
                    if (manual) toast("Не удалось проверить обновление")
                    return@runOnUiThread
                }
                if (info.versionCode <= BuildConfig.VERSION_CODE) {
                    if (manual) toast("Установлена последняя версия (${BuildConfig.VERSION_NAME})")
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle("Доступно обновление ${info.versionName}")
                    .setMessage(info.notes.ifBlank { "Скачать и установить новую версию?" })
                    .setPositiveButton("Скачать") { _, _ -> doUpdate(info) }
                    .setNegativeButton("Позже", null)
                    .show()
            }
        }.start()
    }

    private fun doUpdate(info: UpdateChecker.Latest) {
        toast("Скачиваю ${info.versionName}…")
        Thread {
            val apk = File(cacheDir, "update-${info.versionCode}.apk")
            val ok = runCatching { UpdateChecker.download(apk, info) }.getOrDefault(false)
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    apk.delete()
                    return@runOnUiThread
                }
                if (!ok) {
                    toast("Не удалось скачать обновление")
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle("Установить ${info.versionName}?")
                    .setMessage("Автоматика ПТФ будет остановлена на время установки.")
                    .setPositiveButton("Установить") { _, _ ->
                        FogBrakeService.stop(this)
                        Thread {
                            try {
                                val out = runCatching { UpdateChecker.install(this, apk) }
                                    .getOrElse { it.message ?: "ошибка" }
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    if (out.contains("Success")) {
                                        toast("Обновление установлено")
                                    } else {
                                        toast("Не удалось установить: ${out.take(180)}")
                                        // Поднимаем обратно только то, что было включено.
                                        if (settings.get().master) FogBrakeService.start(this)
                                    }
                                }
                            } finally {
                                apk.delete()
                            }
                        }.start()
                    }
                    .setNegativeButton("Отмена") { _, _ -> apk.delete() }
                    .show()
            }
        }.start()
    }

    private fun showDiagnostics() {
        val snap = FogBrakeEngine.snapshot.value
        val all = FogBrakeEngine.recentDecisions()
        val shown = all.takeLast(40)
        val text = buildString {
            append("Состояние: ").append(FogBrakeEngine.status.value.line).append('\n')
            append("Причина: ").append(snap?.reason ?: "—").append("\n\n")
            append("Логи: ").append(all.size).append(" / лимит ")
                .append(FogBrakeEngine.LOG_LIMIT)
                .append(" (показаны последние ").append(shown.size).append(")\n\n")
            append(if (shown.isEmpty()) "Логов пока нет" else shown.joinToString("\n"))
        }
        AlertDialog.Builder(this)
            .setTitle("Диагностика")
            .setMessage(text)
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Очистить") { _, _ ->
                FogBrakeEngine.clearLogs()
                toast("Логи очищены")
            }
            .show()
    }

    private fun openThanks() {
        val url = getString(R.string.thanks_url)
        if (url.isBlank()) {
            toast("Ссылка для благодарности пока не настроена")
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure { toast("Не удалось открыть ссылку: ${it.message}") }
    }

    private fun title(s: String) = TextView(this).apply {
        text = s
        textSize = 26f
        setTextColor(FG)
        setPadding(0, 0, 0, dp(10))
    }

    private fun text(s: String, color: Int, size: Float) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun banner(s: String) = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(WARN)
        setBackgroundColor(0xFF1C2230.toInt())
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun cardBg() = GradientDrawable().apply {
        cornerRadius = dp(16).toFloat()
        setColor(Color.parseColor("#161D2E"))
        setStroke(dp(1), Color.parseColor("#2A3350"))
    }

    private fun lampBg(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.argb(38, Color.red(color), Color.green(color), Color.blue(color)))
        setStroke(dp(1), color)
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun fmt0(x: Double) = String.format(Locale.US, "%.0f", x)
    private fun fmt1(x: Double) = String.format(Locale.US, "%.1f", x)

    companion object {
        private val BG = Color.parseColor("#0A0E14")
        private val FG = Color.parseColor("#E0E6F0")
        private val MUTED = Color.parseColor("#9AA6BD")
        private val WARN = Color.parseColor("#FFC66D")
        private val OK = Color.parseColor("#62E6B0")
        private val DANGER = Color.parseColor("#FF7E9B")
        private val ACCENT = Color.parseColor("#8EA6FF")
    }
}
