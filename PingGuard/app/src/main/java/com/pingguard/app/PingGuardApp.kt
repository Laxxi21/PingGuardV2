package com.pingguard.app

import android.app.Application
import com.pingguard.app.data.AndroidNetworkSource
import com.pingguard.app.data.ShapingSettings
import com.pingguard.app.data.TcpProber
import com.pingguard.app.data.TrafficThroughputReader
import com.pingguard.app.data.VpnShaper
import com.pingguard.app.data.WifiLowLatencyBoost
import com.pingguard.app.engine.MonitorEngine

class PingGuardApp : Application() {
    lateinit var engine: MonitorEngine
        private set

    /** Jembatan ke terowongan VPN; terisi hanya saat PingGuardVpnService berjalan. */
    val vpnShaper = VpnShaper()
    val shapingSettings by lazy { ShapingSettings(this) }

    override fun onCreate() {
        super.onCreate()
        val source = AndroidNetworkSource(this)
        engine = MonitorEngine(
            networks = source,
            prober = TcpProber(source),
            throughput = TrafficThroughputReader(),
            boost = WifiLowLatencyBoost(this),
            shaper = vpnShaper,
        )
    }
}
