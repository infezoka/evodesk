package com.evolute.evodeck.core.voice.own

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.evolute.evodeck.core.voice.own.VoiceFlow.Stage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Полоса сверху: «Слушаю…» → фраза → итог. Фокус не берёт, под собой ничего не закрывает. Касание — отмена. Нет права «поверх других окон» —
 * итог показываем всплывающим сообщением.
 */
class VoiceOverlay(private val app: Context, private val cancel: () -> Unit, private val answer: (Boolean) -> Unit) {

    private val main = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private lateinit var head: TextView
    private lateinit var text: TextView
    private lateinit var buttons: View
    private val remove = Runnable { drop() }

    /** Показать и дождаться отрисовки: пока окна не видно, система не даст микрофон. false — окна нет. Не с main. */
    fun open(): Boolean {
        if (!Settings.canDrawOverlays(app)) return false
        val drawn = CountDownLatch(1)
        main.post {
            main.removeCallbacks(remove)
            drop()
            if (runCatching { build(drawn) }.isFailure) {
                drop()
                drawn.countDown()
            }
        }
        return drawn.await(1_500, TimeUnit.MILLISECONDS) && root != null
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), app.resources.displayMetrics).toInt()

    private fun label(size: Float, color: Int) = TextView(app).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        gravity = Gravity.CENTER
        maxLines = 3
    }

    private fun build(drawn: CountDownLatch) {
        val box = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(16), dp(28), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.argb(238, 18, 22, 30))
                cornerRadius = dp(22).toFloat()
            }
            setOnClickListener { cancel() }
        }
        head = label(18f, Color.rgb(120, 190, 255))
        text = label(24f, Color.WHITE)
        buttons = LinearLayout(app).apply {
            gravity = Gravity.CENTER
            for ((title, yes) in listOf("Да, открыть" to true, "Нет" to false)) addView(Button(app).apply {
                this.text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setOnClickListener { answer(yes) }
            }, LinearLayout.LayoutParams(dp(220), dp(72)).apply { setMargins(dp(8), dp(10), dp(8), 0) })
            visibility = View.GONE
        }
        box.addView(head)
        box.addView(text)
        box.addView(buttons)
        fill(Stage.LISTENING, "")
        val lp = WindowManager.LayoutParams(
            dp(620), WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(40)
            title = "EvoDeck голос"
        }
        box.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                box.viewTreeObserver.removeOnPreDrawListener(this)
                // Следующий кадр: к нему окно уже на экране и система о нём знает.
                box.postOnAnimation { main.postDelayed({ drawn.countDown() }, 60) }
                return true
            }
        })
        app.getSystemService(WindowManager::class.java).addView(box, lp)
        root = box
    }

    fun show(stage: Stage, line: String) {
        main.post {
            if (root != null) {
                fill(stage, line)
                main.removeCallbacks(remove)
                if (stage == Stage.DONE || stage == Stage.FAILED) main.postDelayed(remove, if (stage == Stage.DONE) DONE_MS else FAILED_MS)
            } else if (stage == Stage.DONE || stage == Stage.FAILED || stage == Stage.CONFIRM) {
                runCatching { Toast.makeText(app, line, Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun fill(stage: Stage, line: String) {
        head.text = when (stage) {
            Stage.LISTENING -> "Слушаю…"
            Stage.HEARD -> "Понял"
            Stage.CONFIRM -> "Скажите «да, открывай» или «нет»"
            Stage.DONE -> "Готово"
            Stage.FAILED -> "Голос EvoDeck"
        }
        text.text = line
        text.visibility = if (line.isEmpty()) View.GONE else View.VISIBLE
        buttons.visibility = if (stage == Stage.CONFIRM) View.VISIBLE else View.GONE
    }

    private fun drop() {
        root?.let { runCatching { app.getSystemService(WindowManager::class.java).removeViewImmediate(it) } }
        root = null
    }

    private companion object {
        const val DONE_MS = 2_500L
        const val FAILED_MS = 4_500L
    }
}
