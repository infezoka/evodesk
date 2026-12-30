package com.evolute.evodeck.core.dim

import com.evolute.evodeck.core.cluster.ClusterDim

/**
 * Подписи карточки «Затемнение» (раздел «Обслуживание»): одна карточка для
 * экрана ГУ ([ScreenDim], Extra Dim — 0 % = выкл, больше — темнее) и приборки
 * ([ClusterDim], яркость QNX 0…100, 100 % = штатная). Шкалы у них разные по
 * смыслу, поэтому подписи явные: «ГУ: затемнение 40%», «Приборка: яркость 50%».
 * Без Android — проверяется на JVM.
 */
object DimSummary {
    const val TITLE = "Затемнение"

    /** Подпись экрана ГУ: «выкл» или «затемнение 40%». */
    fun screen(percent: Int): String =
        if (ScreenDim.isActive(percent)) "затемнение ${ScreenDim.clamp(percent)}%" else "выкл"

    /** Подпись приборки: «штатно» (100 %) или «яркость 50%». */
    fun cluster(percent: Int): String {
        val p = ClusterDim.clamp(percent)
        return if (p >= ClusterDim.MAX_PERCENT) "штатно" else "яркость $p%"
    }

    /**
     * Короткое значение для плитки обзора (5 плиток в ряд, 20 sp): «ГУ 40% · пр. 50%».
     * У ГУ — процент затемнения (или «выкл»), у приборки — яркость (100% = штатная).
     */
    fun value(screenPercent: Int, clusterPercent: Int): String {
        val s = if (ScreenDim.isActive(screenPercent)) "${ScreenDim.clamp(screenPercent)}%" else "выкл"
        return "ГУ $s · пр. ${ClusterDim.clamp(clusterPercent)}%"
    }

    /** Что-то затемнено (ГУ включено, приборка ниже штатной или ночной режим ГУ). */
    fun active(screenPercent: Int, clusterPercent: Int, nightOn: Boolean = false): Boolean =
        ScreenDim.isActive(screenPercent) || ClusterDim.clamp(clusterPercent) < ClusterDim.MAX_PERCENT || nightOn

    /** Подсказка под значением: есть ли ночной режим ГУ. */
    fun hint(night: ScreenDim.NightConfig): String {
        val n = night.normalized()
        return if (n.enabled) {
            "ночь ${ScreenDim.formatMinute(n.startMinute)}–${ScreenDim.formatMinute(n.endMinute)} · ГУ ${n.percent}%"
        } else {
            "экран ГУ и яркость приборки"
        }
    }
}
