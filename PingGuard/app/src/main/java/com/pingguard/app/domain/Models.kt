package com.pingguard.app.domain

enum class Transport { WIFI, CELLULAR }

enum class WifiBand { GHZ_2_4, GHZ_5, GHZ_6 }

enum class Quality { UNKNOWN, STABLE, FAIR, UNSTABLE }

enum class BoostStatus { OFF, WAITING_FOR_WIFI, HELD, UNSUPPORTED }

enum class Advice {
    WIFI_WEAK_SIGNAL,
    SIGNAL_DEGRADING,
    WIFI_PREFER_5GHZ,
    CELLULAR_BETTER,
    WIFI_BETTER,
    BACKGROUND_TRAFFIC,
    ALL_UNSTABLE,
}

enum class Trend { RISING, STEADY, FALLING }

enum class SignalState { UNKNOWN, GOOD, DEGRADING, WEAK, RECOVERING }

/** Tahap penstabil: STEADY -> WATCH -> PROTECT -> RECOVERING -> STEADY. */
enum class Stage { STEADY, WATCH, PROTECT, RECOVERING }

data class ProbeTarget(val host: String, val port: Int)

data class NetworkInfo(
    val id: Long,
    val transport: Transport,
    val rssiDbm: Int? = null,
    val wifiBand: WifiBand? = null,
    val linkSpeedMbps: Int? = null,
)

data class LatencyStats(
    val sampleCount: Int,
    val avgMs: Int?,
    val minMs: Int?,
    val maxMs: Int?,
    val jitterMs: Int?,
    val lossPercent: Int,
    val quality: Quality,
) {
    val isReady: Boolean get() = quality != Quality.UNKNOWN
}

data class Prediction(
    /** Estimasi latensi yang tahan lonjakan dan dibatasi laju perubahannya. */
    val stableMs: Int?,
    val trend: Trend,
    /** 0..100: seberapa besar kemungkinan latensi sedang/akan naik tajam. */
    val spikeRisk: Int,
    val spikeNow: Boolean,
    /** Perkiraan delay antrean (ms) di jalur jaringan: latensi cepat dikurangi lantai latensi. */
    val queueDelayMs: Int = 0,
)

data class SignalReading(val state: SignalState, val slopeDbPer10s: Double?)

data class SmartStatus(
    val stableMs: Int? = null,
    val trend: Trend = Trend.STEADY,
    val spikeRisk: Int = 0,
    val signal: SignalState = SignalState.UNKNOWN,
    val signalSlopeDbPer10s: Double? = null,
    val stage: Stage = Stage.STEADY,
    val recoveryPercent: Int = 100,
    val queueDelayMs: Int = 0,
)

data class NetworkReport(
    val info: NetworkInfo,
    val stats: LatencyStats,
    /** null = sampel terakhir timeout/gagal (atau belum ada sampel bila [history] kosong). */
    val lastRttMs: Long?,
    /** Riwayat RTT terbaru; null = paket hilang. */
    val history: List<Long?>,
    val smart: SmartStatus = SmartStatus(),
)

data class MonitorState(
    val running: Boolean = false,
    val reports: List<NetworkReport> = emptyList(),
    val advice: List<Advice> = emptyList(),
    val boost: BoostStatus = BoostStatus.OFF,
    /** Throughput seluruh perangkat (Mbps); null bila belum terukur/tidak didukung. */
    val throughputMbps: Double? = null,
    val shaping: ShapingStatus = ShapingStatus(),
)

/** Batas laju trafik latar dalam bit/dtk; null = tanpa batas. */
data class RateLimits(val upBps: Long? = null, val downBps: Long? = null)

enum class Posture { OFF, NORMAL, WEAK_SIGNAL }

/** Status pembatas trafik latar untuk UI. */
data class ShapingStatus(
    val posture: Posture = Posture.OFF,
    val limits: RateLimits = RateLimits(),
    /** Laju trafik latar yang benar-benar lewat terowongan (bps, dihaluskan). */
    val upBps: Long = 0,
    val downBps: Long = 0,
)
