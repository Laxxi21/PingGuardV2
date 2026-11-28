package com.pingguard.app.domain

import kotlin.math.abs
import kotlin.math.roundToInt

/** Menghitung [LatencyStats] dari riwayat RTT (null = paket hilang). Murni, tanpa state. */
object LatencyAnalyzer {
    const val MIN_SAMPLES = 5

    fun analyze(history: List<Long?>): LatencyStats {
        val ok = history.filterNotNull()
        val lossPercent = if (history.isEmpty()) 0 else ((history.size - ok.size) * 100.0 / history.size).roundToInt()
        if (history.size < MIN_SAMPLES) {
            return LatencyStats(history.size, ok.averageOrNull(), ok.minOrNull()?.toInt(), ok.maxOrNull()?.toInt(), null, lossPercent, Quality.UNKNOWN)
        }
        val avg = ok.averageOrNull()
        val jitter = if (ok.size >= 2) ok.zipWithNext { a, b -> abs(b - a).toDouble() }.average().roundToInt() else null
        val quality = when {
            ok.isEmpty() || lossPercent >= 10 || (jitter ?: 0) >= 40 || (avg ?: 0) >= 150 -> Quality.UNSTABLE
            lossPercent >= 3 || (jitter ?: 0) >= 15 || (avg ?: 0) >= 80 -> Quality.FAIR
            else -> Quality.STABLE
        }
        return LatencyStats(history.size, avg, ok.minOrNull()?.toInt(), ok.maxOrNull()?.toInt(), jitter, lossPercent, quality)
    }

    private fun List<Long>.averageOrNull(): Int? = if (isEmpty()) null else average().roundToInt()
}
