package com.evolute.fogbrake.engine

/** Режим работы задних ПТФ как дополнительного сигнала торможения. */
enum class FogMode {
    /** Гореть всё время, пока идёт рекуперация. */
    STEADY,

    /** Мигать, чтобы торможение было заметнее. */
    BLINK
}

/**
 * Настройки «стоп-сигнала из задних ПТФ».
 *
 * Это не замена штатным стоп-сигналам: задний противотуманный фонарь ярче,
 * расположен иначе и в ясную погоду может слепить. По умолчанию выключено.
 */
data class FogBrakeSettings(
    val master: Boolean = false,
    val mode: FogMode = FogMode.STEADY,
    /** Ниже этой скорости автоматика не вмешивается. */
    val minSpeedKmh: Double = 10.0,
    /** При заряде ВВБ выше этого порога рекуперация может не включаться — не трогаем ПТФ. */
    val maxSocPct: Double = 95.0,
    /** Порог включения по мощности рекуперации, кВт (по модулю). */
    val regenOnKw: Double = 1.5,
    /** Порог выключения с гистерезисом, кВт (по модулю). */
    val regenOffKw: Double = 0.8,
    /** Порог включения по току ВВБ, А (по модулю). */
    val regenOnA: Double = 5.0,
    /** Порог выключения по току ВВБ, А (по модулю). */
    val regenOffA: Double = 3.0,
    /** Данные старше этого возраста считаются недостоверными. */
    val staleMs: Long = 600,
    /** Рекуперация должна держаться столько, прежде чем включить ПТФ. */
    val debounceOnMs: Long = 250,
    /** Минимальное время горения, чтобы не мигать на границе. */
    val minOnMs: Long = 400,
    /** Минимальная пауза перед повторным включением. */
    val minOffMs: Long = 300,
    /** Период «горит» в режиме моргания. */
    val blinkOnMs: Long = 350,
    /** Период «не горит» в режиме моргания. */
    val blinkOffMs: Long = 350,
    /** После этого времени моргание переходит в постоянное горение. */
    val blinkMaxMs: Long = 15_000,
    /** Максимальное непрерывное горение за одну рекуперацию. */
    val maxOnMs: Long = 30_000,
    /** Защита от слишком частых включений. */
    val maxActivationsPerMin: Int = 20,
    /** Сколько ждать подтверждения состояния лампы после записи. */
    val writeGraceMs: Long = 1_500,
    /** Сколько противоречие «ожидали X, лампа Y» должно держаться, чтобы счесть это ручным режимом. */
    val manualConfirmMs: Long = 2_500,
    /** Сколько лампа должна пробыть выключенной, чтобы снять «ручной» захват. */
    val userReleaseMs: Long = 2_000,
    /** Период heartbeat для watchdog в EvoCar serve. */
    val heartbeatMs: Long = 1_000,
    /**
     * Сколько машина должна простоять (скорость ≈ 0), чтобы считать поездку
     * законченной и вернуть прежний режим освещения. По умолчанию 3 минуты.
     */
    val tripEndIdleMs: Long = 180_000
) {
    fun validated(): FogBrakeSettings {
        val d = FogBrakeSettings()
        fun dbl(x: Double, def: Double) = if (x.isFinite()) x else def
        val on = dbl(regenOnKw, d.regenOnKw).coerceIn(0.5, 100.0)
        val off = dbl(regenOffKw, d.regenOffKw).coerceIn(0.2, on - 0.1)
        val onA = dbl(regenOnA, d.regenOnA).coerceIn(2.0, 300.0)
        val offA = dbl(regenOffA, d.regenOffA).coerceIn(0.2, onA - 0.1)
        return copy(
            minSpeedKmh = dbl(minSpeedKmh, d.minSpeedKmh).coerceIn(1.0, 180.0),
            maxSocPct = dbl(maxSocPct, d.maxSocPct).coerceIn(50.0, 100.0),
            regenOnKw = on,
            regenOffKw = off,
            regenOnA = onA,
            regenOffA = offA,
            staleMs = staleMs.coerceIn(200L, 1_500L),
            debounceOnMs = debounceOnMs.coerceIn(100L, 1_000L),
            minOnMs = minOnMs.coerceIn(0L, 2_000L),
            minOffMs = minOffMs.coerceIn(200L, 2_000L),
            blinkOnMs = blinkOnMs.coerceIn(200L, 1_000L),
            blinkOffMs = blinkOffMs.coerceIn(200L, 1_000L),
            blinkMaxMs = blinkMaxMs.coerceIn(3_000L, 60_000L),
            maxOnMs = maxOnMs.coerceIn(5_000L, 120_000L),
            maxActivationsPerMin = maxActivationsPerMin.coerceIn(1, 20),
            writeGraceMs = writeGraceMs.coerceIn(500L, 3_000L),
            manualConfirmMs = manualConfirmMs.coerceIn(1_000L, 5_000L),
            userReleaseMs = userReleaseMs.coerceIn(1_000L, 5_000L),
            heartbeatMs = heartbeatMs.coerceIn(500L, 2_000L),
            tripEndIdleMs = tripEndIdleMs.coerceIn(30_000L, 900_000L)
        )
    }

    companion object {
        fun encode(s: FogBrakeSettings): String =
            "master=${s.master};mode=${s.mode.name};minSpeed=${s.minSpeedKmh};" +
                "maxSoc=${s.maxSocPct};regenOn=${s.regenOnKw};regenOff=${s.regenOffKw};" +
                "regenOnA=${s.regenOnA};regenOffA=${s.regenOffA};" +
                "staleMs=${s.staleMs};debounceOnMs=${s.debounceOnMs};" +
                "minOnMs=${s.minOnMs};minOffMs=${s.minOffMs};" +
                "blinkOnMs=${s.blinkOnMs};blinkOffMs=${s.blinkOffMs};" +
                "blinkMaxMs=${s.blinkMaxMs};maxOnMs=${s.maxOnMs};" +
                "maxActivations=${s.maxActivationsPerMin};" +
                "writeGraceMs=${s.writeGraceMs};manualConfirm=${s.manualConfirmMs};" +
                "userReleaseMs=${s.userReleaseMs};heartbeatMs=${s.heartbeatMs};" +
                "tripEndIdleMs=${s.tripEndIdleMs}"

        fun decode(raw: String?): FogBrakeSettings {
            val kv = raw.orEmpty().split(';').mapNotNull { part ->
                val i = part.indexOf('=')
                if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
            }.toMap()
            val d = FogBrakeSettings()
            fun dbl(key: String, def: Double) = kv[key]?.toDoubleOrNull() ?: def
            fun lng(key: String, def: Long) = kv[key]?.toLongOrNull() ?: def
            fun int(key: String, def: Int) = kv[key]?.toIntOrNull() ?: def
            return FogBrakeSettings(
                master = kv["master"] == "true",
                mode = FogMode.values().firstOrNull { it.name == kv["mode"] } ?: FogMode.STEADY,
                minSpeedKmh = dbl("minSpeed", d.minSpeedKmh),
                maxSocPct = dbl("maxSoc", d.maxSocPct),
                regenOnKw = dbl("regenOn", d.regenOnKw),
                regenOffKw = dbl("regenOff", d.regenOffKw),
                regenOnA = dbl("regenOnA", d.regenOnA),
                regenOffA = dbl("regenOffA", d.regenOffA),
                staleMs = lng("staleMs", d.staleMs),
                debounceOnMs = lng("debounceOnMs", d.debounceOnMs),
                minOnMs = lng("minOnMs", d.minOnMs),
                minOffMs = lng("minOffMs", d.minOffMs),
                blinkOnMs = lng("blinkOnMs", d.blinkOnMs),
                blinkOffMs = lng("blinkOffMs", d.blinkOffMs),
                blinkMaxMs = lng("blinkMaxMs", d.blinkMaxMs),
                maxOnMs = lng("maxOnMs", d.maxOnMs),
                maxActivationsPerMin = int("maxActivations", d.maxActivationsPerMin),
                writeGraceMs = lng("writeGraceMs", d.writeGraceMs),
                manualConfirmMs = lng("manualConfirm", d.manualConfirmMs),
                userReleaseMs = lng("userReleaseMs", d.userReleaseMs),
                heartbeatMs = lng("heartbeatMs", d.heartbeatMs),
                tripEndIdleMs = lng("tripEndIdleMs", d.tripEndIdleMs)
            ).validated()
        }
    }
}
