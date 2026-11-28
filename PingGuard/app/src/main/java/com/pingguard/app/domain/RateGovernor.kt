package com.pingguard.app.domain

import kotlin.math.max
import kotlin.math.min

data class GovernorInput(
    /** Delay antrean terburuk di antara jaringan terukur (ms). */
    val queueDelayMs: Int,
    val stage: Stage,
    val signal: SignalState,
    /** Laju trafik latar terukur (bps). */
    val upBps: Long,
    val downBps: Long,
)

data class GovernorOutput(val limits: RateLimits, val posture: Posture)

/**
 * Pengatur laju trafik latar berbasis delay antrean (mirip LEDBAT/CoDel yang disederhanakan):
 *  - delay antrean di atas target, atau tahap PROTECT -> batas turun cepat (multiplikatif);
 *  - delay rendah dan tahap STEADY/RECOVERING -> batas naik perlahan, lalu dilepas bila sudah longgar;
 *  - sinyal Wi-Fi LEMAH -> batas dijepit ke plafon rendah dan target delay diketatkan.
 * Murni logika (tanpa Android); waktu disuplai pemanggil agar mudah diuji.
 */
class RateGovernor {
    private var capUp: Double? = null
    private var capDown: Double? = null
    private var lastStepMs: Long? = null
    private var holdSteps = 0

    fun reset() {
        capUp = null; capDown = null; lastStepMs = null; holdSteps = 0
    }

    fun update(input: GovernorInput, nowMs: Long): GovernorOutput {
        val weak = input.signal == SignalState.WEAK
        val last = lastStepMs
        if (last == null || nowMs - last >= STEP_MS) {
            lastStepMs = nowMs
            step(input, weak)
        }
        return GovernorOutput(
            RateLimits(capUp?.toLong(), capDown?.toLong()),
            if (weak) Posture.WEAK_SIGNAL else Posture.NORMAL,
        )
    }

    private fun step(input: GovernorInput, weak: Boolean) {
        val target = if (weak) TARGET_WEAK_MS else TARGET_MS
        val floor = if (weak) FLOOR_WEAK_BPS else FLOOR_BPS
        val severe = input.queueDelayMs > target * 3 || input.stage == Stage.PROTECT
        val congested = input.queueDelayMs > target || input.stage == Stage.PROTECT
        val clear = input.queueDelayMs <= target / 2 &&
            (input.stage == Stage.STEADY || input.stage == Stage.RECOVERING)

        if (holdSteps > 0) holdSteps--
        when {
            congested && holdSteps == 0 -> {
                val factor = if (severe) DECREASE_SEVERE else DECREASE
                capUp = decrease(capUp, input.upBps, factor, floor)
                capDown = decrease(capDown, input.downBps, factor, floor)
                holdSteps = HOLD_STEPS
            }
            clear && !congested -> {
                capUp = increase(capUp)
                capDown = increase(capDown)
            }
        }
        if (weak) {
            capUp = min(capUp ?: WEAK_CEIL_UP_BPS, WEAK_CEIL_UP_BPS)
            capDown = min(capDown ?: WEAK_CEIL_DOWN_BPS, WEAK_CEIL_DOWN_BPS)
        }
    }

    private fun decrease(cap: Double?, measuredBps: Long, factor: Double, floor: Double): Double {
        // Pertama kali: pasang batas di bawah laju terukur; berikutnya: kurangi batas yang ada.
        val next = if (cap == null) measuredBps * min(factor, ENGAGE_FROM_MEASURED) else cap * factor
        return max(floor, next)
    }

    private fun increase(cap: Double?): Double? {
        val c = cap ?: return null
        val next = c * INCREASE_FACTOR + INCREASE_ADD_BPS
        return if (next >= RELEASE_BPS) null else next
    }

    private companion object {
        const val STEP_MS = 500L
        const val TARGET_MS = 20
        const val TARGET_WEAK_MS = 10
        const val FLOOR_BPS = 300_000.0
        const val FLOOR_WEAK_BPS = 128_000.0
        const val WEAK_CEIL_UP_BPS = 256_000.0
        const val WEAK_CEIL_DOWN_BPS = 1_000_000.0
        const val DECREASE = 0.85
        const val DECREASE_SEVERE = 0.65
        const val HOLD_STEPS = 2
        const val ENGAGE_FROM_MEASURED = 0.8
        const val INCREASE_FACTOR = 1.04
        const val INCREASE_ADD_BPS = 20_000.0
        const val RELEASE_BPS = 40_000_000.0
    }
}
