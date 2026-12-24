package com.evolute.evodeck.core.fogbrake

/**
 * Семантика сырых сигналов, которые использует ПТФ-автоматика.
 *
 * На F515 `VCU_BRAKEPEDALSTATEVALID` = 0 означает «значение достоверно»,
 * а не «недостоверно». Это проверено на машине: при движении и рекуперации
 * сигнал равен 0, педаль при этом исправна.
 */
object FogSignals {
    /** 0 — достоверно; 1 — недостоверно. null — сигнала нет. */
    fun pedalValid(raw: Double?): Boolean? = raw?.let { it == 0.0 }

    /** Любой ненулевой сигнал — «включено» (лампы, двери, свет). */
    fun on(raw: Double?): Boolean? = raw?.let { it != 0.0 }
}
