package com.pingguard.app.data

import android.net.TrafficStats
import android.os.SystemClock
import com.pingguard.app.engine.ThroughputReader

class TrafficThroughputReader : ThroughputReader {
    private var lastBytes = -1L
    private var lastAtMs = 0L

    override fun sampleMbps(): Double? {
        val rx = TrafficStats.getTotalRxBytes()
        val tx = TrafficStats.getTotalTxBytes()
        if (rx == TrafficStats.UNSUPPORTED.toLong() || tx == TrafficStats.UNSUPPORTED.toLong()) return null
        val bytes = rx + tx
        val at = SystemClock.elapsedRealtime()
        val prevBytes = lastBytes
        val prevAt = lastAtMs
        lastBytes = bytes
        lastAtMs = at
        if (prevBytes < 0 || at <= prevAt) return null
        return (bytes - prevBytes) * 8.0 / 1_000_000.0 / ((at - prevAt) / 1000.0)
    }
}
