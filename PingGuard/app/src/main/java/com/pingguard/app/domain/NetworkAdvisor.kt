package com.pingguard.app.domain

/** Menurunkan saran dari hasil ukur; tidak mengubah jaringan apa pun. */
object NetworkAdvisor {
    private const val WEAK_RSSI_DBM = -75
    private const val MIN_RELATIVE_GAP = 0.25
    private const val MIN_ABSOLUTE_GAP = 10.0
    private const val BACKGROUND_TRAFFIC_MBPS = 2.0
    private const val SPIKE_RISK_FOR_TRAFFIC = 40

    fun advise(reports: List<NetworkReport>, throughputMbps: Double? = null): List<Advice> {
        val advice = mutableListOf<Advice>()
        val ready = reports.filter { it.stats.isReady }
        if (ready.isNotEmpty() && ready.all { it.stats.quality == Quality.UNSTABLE }) {
            advice += Advice.ALL_UNSTABLE
        }

        val wifi = reports.firstOrNull { it.info.transport == Transport.WIFI }
        val cellular = reports.firstOrNull { it.info.transport == Transport.CELLULAR }

        if (wifi != null) {
            val rssi = wifi.info.rssiDbm
            if ((rssi != null && rssi <= WEAK_RSSI_DBM) || wifi.smart.signal == SignalState.WEAK) {
                advice += Advice.WIFI_WEAK_SIGNAL
            } else if (wifi.smart.signal == SignalState.DEGRADING) {
                advice += Advice.SIGNAL_DEGRADING
            }
            val quality = wifi.stats.quality
            if (wifi.info.wifiBand == WifiBand.GHZ_2_4 &&
                (quality == Quality.FAIR || quality == Quality.UNSTABLE)
            ) {
                advice += Advice.WIFI_PREFER_5GHZ
            }
        }

        if (wifi != null && cellular != null && wifi.stats.isReady && cellular.stats.isReady) {
            val wifiScore = score(wifi.stats)
            val cellScore = score(cellular.stats)
            when {
                isClearlyBetter(cellScore, wifiScore) -> advice += Advice.CELLULAR_BETTER
                isClearlyBetter(wifiScore, cellScore) -> advice += Advice.WIFI_BETTER
            }
        }

        // Throughput besar saat risiko lonjakan tinggi menandakan antrean (bufferbloat) dari trafik latar.
        if (throughputMbps != null && throughputMbps >= BACKGROUND_TRAFFIC_MBPS &&
            reports.any { it.smart.spikeRisk >= SPIKE_RISK_FOR_TRAFFIC }
        ) {
            advice += Advice.BACKGROUND_TRAFFIC
        }
        return advice
    }

    /** Skor lebih kecil = lebih baik. Jitter dan loss dibobot lebih berat karena paling terasa di game. */
    fun score(stats: LatencyStats): Double =
        (stats.avgMs ?: 500) + 3.0 * (stats.jitterMs ?: 0) + 20.0 * stats.lossPercent

    private fun isClearlyBetter(candidate: Double, other: Double): Boolean =
        candidate < other * (1 - MIN_RELATIVE_GAP) && other - candidate >= MIN_ABSOLUTE_GAP
}
