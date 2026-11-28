package com.pingguard.app.domain

/** Memutuskan kapan perlu memberi peringatan yang bisa ditindaklanjuti pengguna (dengan cooldown). */
object AlertPolicy {
    const val COOLDOWN_MS = 90_000L
    private val ACTIONABLE = listOf(
        Advice.CELLULAR_BETTER,
        Advice.WIFI_WEAK_SIGNAL,
        Advice.BACKGROUND_TRAFFIC,
    )

    fun alertFor(state: MonitorState, nowMs: Long, lastAlertMs: Long?): Advice? {
        if (lastAlertMs != null && nowMs - lastAlertMs < COOLDOWN_MS) return null
        if (state.reports.none { it.smart.stage == Stage.PROTECT }) return null
        return ACTIONABLE.firstOrNull { it in state.advice }
    }
}
