package com.pingguard.app.domain

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Prediktor lonjakan latensi per jaringan (stateful, tanpa dependensi Android).
 *
 * - baseline: EWMA lambat yang di-winsorize, sehingga satu lonjakan tidak meracuni "kondisi normal".
 * - dev: deviasi normal ala Jacobson/Karels (dipakai TCP RTO), adaptasinya sengaja lambat untuk outlier.
 * - risiko: gabungan z-score (fast vs baseline), tren median, loss terbaru, dan lonjakan sesaat.
 * - stable: median 5 sampel yang laju perubahannya dibatasi, jadi tidak lonjak/anjlok mendadak.
 */
class LatencyPredictor {
    private var baseline: Double? = null
    private var dev = MIN_DEV_MS
    private var fast = 0.0
    private var stable = 0.0
    private val recent = ArrayDeque<Double>()
    private val floorWindow = ArrayDeque<Double>()
    private val lossFlags = ArrayDeque<Boolean>()

    fun update(rtt: Long?): Prediction {
        lossFlags.addLast(rtt == null)
        if (lossFlags.size > LOSS_WINDOW) lossFlags.removeFirst()

        var spikeNow = false
        if (rtt != null) {
            val sample = rtt.toDouble()
            val base = baseline
            if (base == null) {
                baseline = sample
                fast = sample
                stable = sample
            } else {
                spikeNow = sample > base + SPIKE_K * dev + SPIKE_FLOOR_MS
                val deviation = abs(sample - base)
                baseline = base + BASELINE_ALPHA * (min(sample, base + CLIP_K * dev) - base)
                val alpha = if (deviation <= CLIP_K * dev) DEV_ALPHA else DEV_ALPHA_OUTLIER
                dev = max(MIN_DEV_MS, dev + alpha * (min(deviation, OUTLIER_CAP_K * dev) - dev))
                fast += FAST_ALPHA * (sample - fast)
            }
            recent.addLast(sample)
            if (recent.size > TREND_WINDOW) recent.removeFirst()
            floorWindow.addLast(sample)
            if (floorWindow.size > FLOOR_WINDOW) floorWindow.removeFirst()

            val target = median(recent.toList().takeLast(STABLE_WINDOW))
            val maxStep = max(MIN_STEP_MS, stable * MAX_STEP_RATIO)
            stable += (target - stable).coerceIn(-maxStep, maxStep)
        }

        val base = baseline
        if (base == null) return Prediction(null, Trend.STEADY, riskFromLoss().roundToInt(), false)

        val slope = trendSlope()
        val trend = when {
            slope >= TREND_SLOPE_MS && fast > base + 2 * dev -> Trend.RISING
            slope <= -TREND_SLOPE_MS -> Trend.FALLING
            else -> Trend.STEADY
        }
        val riskLevel = ((fast - base) / dev * Z_TO_RISK).coerceIn(0.0, MAX_LEVEL_RISK)
        val riskTrend = if (trend == Trend.RISING) (slope * SLOPE_TO_RISK).coerceIn(0.0, MAX_TREND_RISK) else 0.0
        val riskSpike = if (spikeNow) SPIKE_RISK else 0.0
        val risk = (riskLevel + riskTrend + riskFromLoss() + riskSpike).coerceIn(0.0, 100.0)
        return Prediction(stable.roundToInt(), trend, risk.roundToInt(), spikeNow, queueDelayMs())
    }

    /**
     * Delay antrean = latensi cepat saat ini dikurangi "lantai" latensi (persentil-10 dari ~300 sampel).
     * Berbeda dari baseline EWMA, lantai ini tidak ikut naik perlahan saat kongesti berkepanjangan,
     * sehingga pengatur laju (RateGovernor) tetap melihat antrean yang menumpuk.
     */
    private fun queueDelayMs(): Int {
        if (floorWindow.size < FLOOR_MIN_SAMPLES) return 0
        val sorted = floorWindow.sorted()
        val floor = sorted[(sorted.size * FLOOR_PERCENTILE).toInt().coerceAtMost(sorted.size - 1)]
        return max(0.0, fast - floor).roundToInt()
    }

    private fun riskFromLoss(): Double {
        if (lossFlags.isEmpty()) return 0.0
        val lossRate = lossFlags.count { it }.toDouble() / lossFlags.size
        return min(MAX_LOSS_RISK, lossRate * 100.0)
    }

    /** Selisih median 3 sampel terbaru vs 3 sebelumnya, per sampel; kebal terhadap satu outlier. */
    private fun trendSlope(): Double {
        if (recent.size < TREND_WINDOW) return 0.0
        val list = recent.toList()
        val old = median(list.subList(0, 3))
        val new = median(list.subList(3, 6))
        return (new - old) / 3.0
    }

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2.0
    }

    private companion object {
        const val MIN_DEV_MS = 3.0
        const val BASELINE_ALPHA = 0.05
        const val DEV_ALPHA = 0.1
        const val DEV_ALPHA_OUTLIER = 0.005
        const val FAST_ALPHA = 0.3
        const val CLIP_K = 3.0
        const val OUTLIER_CAP_K = 10.0
        const val SPIKE_K = 4.0
        const val SPIKE_FLOOR_MS = 25.0
        const val TREND_WINDOW = 6
        const val STABLE_WINDOW = 5
        const val LOSS_WINDOW = 10
        const val TREND_SLOPE_MS = 2.0
        const val MAX_STEP_RATIO = 0.10
        const val MIN_STEP_MS = 2.0
        const val Z_TO_RISK = 10.0
        const val MAX_LEVEL_RISK = 60.0
        const val SLOPE_TO_RISK = 6.0
        const val MAX_TREND_RISK = 25.0
        const val MAX_LOSS_RISK = 30.0
        const val SPIKE_RISK = 15.0
        const val FLOOR_WINDOW = 300
        const val FLOOR_MIN_SAMPLES = 30
        const val FLOOR_PERCENTILE = 0.10
    }
}
