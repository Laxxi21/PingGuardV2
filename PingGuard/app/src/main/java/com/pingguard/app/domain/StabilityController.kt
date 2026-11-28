package com.pingguard.app.domain

data class StabilityDecision(
    val stage: Stage,
    /** Jeda antar probe berikutnya; dipercepat saat risiko naik agar lonjakan terdeteksi lebih dini. */
    val probeIntervalMs: Long,
    val recoveryPercent: Int,
)

/**
 * Mesin status 4 tahap dengan histeresis:
 *  STEADY -> WATCH -> PROTECT -> RECOVERING -> STEADY.
 * Naik tahap cepat (2 tick buruk berturut-turut), turun tahap lambat (tick tenang berturut-turut),
 * dan interval probe dikembalikan secara linear selama RECOVERING, bukan sekaligus.
 */
class StabilityController(
    private val baseIntervalMs: Long,
    private val minIntervalMs: Long,
) {
    var stage: Stage = Stage.STEADY
        private set
    private var calmTicks = 0
    private var hotTicks = 0

    fun update(prediction: Prediction, signal: SignalState, lossPercent: Int): StabilityDecision {
        val hotNow = prediction.spikeRisk >= HOT_RISK || signal == SignalState.WEAK || lossPercent >= HOT_LOSS_PERCENT
        val warnNow = prediction.spikeRisk >= WARN_RISK || signal == SignalState.DEGRADING ||
            (prediction.trend == Trend.RISING && prediction.spikeRisk >= TREND_WARN_RISK)
        val calmNow = prediction.spikeRisk < CALM_RISK && lossPercent < CALM_LOSS_PERCENT &&
            signal != SignalState.WEAK && signal != SignalState.DEGRADING

        hotTicks = if (hotNow) hotTicks + 1 else 0
        calmTicks = if (calmNow) calmTicks + 1 else 0

        val previous = stage
        stage = when (previous) {
            Stage.STEADY -> when {
                hotTicks >= HOT_TICKS_TO_PROTECT -> Stage.PROTECT
                warnNow || hotNow -> Stage.WATCH
                else -> Stage.STEADY
            }
            Stage.WATCH -> when {
                hotTicks >= HOT_TICKS_TO_PROTECT -> Stage.PROTECT
                calmTicks >= WATCH_CALM_TICKS -> Stage.STEADY
                else -> Stage.WATCH
            }
            Stage.PROTECT -> if (calmTicks >= PROTECT_CALM_TICKS) Stage.RECOVERING else Stage.PROTECT
            Stage.RECOVERING -> when {
                hotTicks >= HOT_TICKS_TO_PROTECT -> Stage.PROTECT
                calmTicks >= RECOVERY_TICKS -> Stage.STEADY
                else -> Stage.RECOVERING
            }
        }
        if (stage != previous) {
            calmTicks = 0 // progres tahap baru dihitung dari nol
            if (stage == Stage.PROTECT) hotTicks = 0
        }

        val progress = if (stage == Stage.RECOVERING) (calmTicks.toDouble() / RECOVERY_TICKS).coerceIn(0.0, 1.0) else 0.0
        val interval = when (stage) {
            Stage.STEADY -> baseIntervalMs.toDouble()
            Stage.WATCH -> baseIntervalMs * WATCH_FACTOR
            Stage.PROTECT -> baseIntervalMs * PROTECT_FACTOR
            Stage.RECOVERING -> baseIntervalMs * (PROTECT_FACTOR + (1 - PROTECT_FACTOR) * progress)
        }
        val recovery = when (stage) {
            Stage.STEADY -> 100
            Stage.RECOVERING -> (progress * 100).toInt()
            else -> 0
        }
        return StabilityDecision(stage, interval.toLong().coerceAtLeast(minIntervalMs), recovery)
    }

    private companion object {
        const val HOT_RISK = 70
        const val WARN_RISK = 40
        const val TREND_WARN_RISK = 25
        const val CALM_RISK = 30
        const val HOT_LOSS_PERCENT = 10
        const val CALM_LOSS_PERCENT = 3
        const val HOT_TICKS_TO_PROTECT = 2
        const val WATCH_CALM_TICKS = 8
        const val PROTECT_CALM_TICKS = 5
        const val RECOVERY_TICKS = 12
        const val WATCH_FACTOR = 0.6
        const val PROTECT_FACTOR = 0.4
    }
}
