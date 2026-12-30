package com.evolute.evodeck.core.fullscreen

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import com.evolute.evodeck.core.Journal

/**
 * Пустой прозрачный экран на четверть секунды: после выключения «Полного экрана» заставляет систему заново показать
 * верхнюю и нижнюю полосы.
 *
 * Тестер: полосы остаются чёрными, пока не перейти на другой экран EvoDeck. SeresSystemUI пересчитывает вид полос по
 * смене списка окон (`windowsInfoObserver` в `CarNavigationBar`), а управление панелями Android передаёт новому окну в
 * фокусе. Выключение тумблера не меняет ни того, ни другого. Этот экран меняет оба — и сразу закрывается, пользователь
 * остаётся там, где был. На машине не проверено.
 */
class BarsRefreshActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideAnimation()
        // Тема задаёт чёрный statusBarColor: без этого экран сам рисовал бы чёрные полосы на время показа.
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }
    }

    override fun onResume() {
        super.onResume()
        main.postDelayed({ close() }, HOLD_MS)
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacksAndMessages(null)
        close()
    }

    private fun close() {
        if (isFinishing) return
        finish()
        overrideAnimation()
    }

    @Suppress("DEPRECATION")
    private fun overrideAnimation() = overridePendingTransition(0, 0)

    companion object {
        private const val HOLD_MS = 250L
        /** Окна EvoDeck сначала получают свою просьбу показать панели. */
        private const val AFTER_WINDOWS_MS = 150L

        /** Нужен, только когда выключили при открытом EvoDeck: уход на другой экран обновит полосы сам. */
        internal fun needed(evoVisible: Boolean, mapsHold: Boolean): Boolean = evoVisible && !mapsHold

        fun launch(app: Context) {
            Handler(Looper.getMainLooper()).postDelayed({
                // За это время могли уйти в другое приложение (запуск вернул бы EvoDeck поверх него) или включить снова.
                if (EvoFullscreen.barsWanted(app) || !EvoFullscreen.visible) return@postDelayed
                runCatching {
                    app.startActivity(
                        Intent(app, BarsRefreshActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    )
                }.onFailure { Journal.err("Полный экран: обновление полос", it) }
            }, AFTER_WINDOWS_MS)
        }
    }
}
