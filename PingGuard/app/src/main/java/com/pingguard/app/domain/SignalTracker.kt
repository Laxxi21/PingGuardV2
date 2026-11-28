package com.pingguard.app.domain

/**
 * Melacak RSSI Wi-Fi: dihaluskan, dihitung kemiringannya (dB per 10 detik), lalu dipetakan ke
 * [SignalState] dengan histeresis supaya status tidak berkedip di sekitar ambang.
 * Sinyal pulih selalu lewat RECOVERING dulu sebelum dianggap GOOD.
 */
class SignalTracker {
    private var smoothed: Double? = null
    private val window = ArrayDeque<Pair<Long, Double>>()
    private var state = SignalState.UNKNOWN

    fun update(rssiDbm: Int?, nowMs: Long): SignalReading {
        if (rssiDbm == null) {
            smoothed = null
            window.clear()
            state = SignalState.UNKNOWN
            return SignalReading(state, null)
        }
        val value = smoothed?.let { it + ALPHA * (rssiDbm - it) } ?: rssiDbm.toDouble()
        smoothed = value
        window.addLast(nowMs to value)
        while (window.isNotEmpty() && nowMs - window.first().first > WINDOW_MS) window.removeFirst()
        val slope = slopePer10s()
        state = next(state, value, slope)
        return SignalReading(state, slope)
    }

    private fun next(current: SignalState, rssi: Double, slope: Double?): SignalState {
        if (rssi <= WEAK_ENTER_DBM) return SignalState.WEAK
        return when (current) {
            SignalState.WEAK -> if (rssi >= WEAK_EXIT_DBM) SignalState.RECOVERING else SignalState.WEAK
            SignalState.RECOVERING -> if (rssi >= GOOD_ENTER_DBM) SignalState.GOOD else SignalState.RECOVERING
            SignalState.UNKNOWN, SignalState.GOOD, SignalState.DEGRADING -> when {
                slope != null && slope <= DEGRADE_SLOPE && rssi <= DEGRADE_MAX_DBM -> SignalState.DEGRADING
                current == SignalState.DEGRADING && (slope == null || slope > DEGRADE_EXIT_SLOPE) -> SignalState.GOOD
                current == SignalState.UNKNOWN -> SignalState.GOOD
                else -> current
            }
        }
    }

    private fun slopePer10s(): Double? {
        if (window.size < MIN_POINTS) return null
        val spanMs = window.last().first - window.first().first
        if (spanMs < MIN_SPAN_MS) return null
        val t0 = window.first().first
        val xs = window.map { (it.first - t0) / 1000.0 }
        val ys = window.map { it.second }
        val meanX = xs.average()
        val meanY = ys.average()
        var num = 0.0
        var den = 0.0
        for (i in xs.indices) {
            num += (xs[i] - meanX) * (ys[i] - meanY)
            den += (xs[i] - meanX) * (xs[i] - meanX)
        }
        return if (den == 0.0) null else num / den * 10.0
    }

    private companion object {
        const val ALPHA = 0.3
        const val WINDOW_MS = 20_000L
        const val MIN_POINTS = 4
        const val MIN_SPAN_MS = 3_000L
        const val WEAK_ENTER_DBM = -75.0
        const val WEAK_EXIT_DBM = -70.0
        const val GOOD_ENTER_DBM = -67.0
        const val DEGRADE_SLOPE = -2.0
        const val DEGRADE_EXIT_SLOPE = -0.5
        const val DEGRADE_MAX_DBM = -55.0
    }
}
