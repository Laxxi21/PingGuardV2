package com.pingguard.app.data

import com.pingguard.app.domain.RateLimits
import com.pingguard.app.engine.TrafficRates
import com.pingguard.app.engine.TrafficShaper
import com.pingguard.app.vpn.ShapingCore

/** Jembatan antara engine dan terowongan VPN; "aktif" hanya selama PingGuardVpnService berjalan. */
class VpnShaper : TrafficShaper {
    @Volatile private var core: ShapingCore? = null
    @Volatile private var last = RateLimits()

    override val active: Boolean get() = core != null

    override fun apply(limits: RateLimits) {
        last = limits
        core?.setLimits(limits)
    }

    override fun rates(): TrafficRates = core?.rates() ?: TrafficRates(0, 0)

    internal fun attach(c: ShapingCore) {
        c.setLimits(last)
        core = c
    }

    internal fun detach() { core = null }
}
