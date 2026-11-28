package com.pingguard.app.vpn

import kotlin.math.max
import kotlin.math.min

/**
 * Token bucket untuk satu arah trafik. Laju dalam bit/dtk (null = tanpa batas).
 * Mulai dalam keadaan PENUH (burst), bukan kosong, supaya paket pertama tidak tertahan.
 */
class TokenBucket(private val nanos: () -> Long = System::nanoTime) {
    private var unlimited = true
    private var bytesPerSec = 0.0
    private var burst = 0.0
    private var tokens = 0.0
    private var last = nanos()

    @Synchronized
    fun setRateBps(bps: Long?) {
        refill()
        if (bps == null) { unlimited = true; return }
        val wasUnlimited = unlimited
        unlimited = false
        bytesPerSec = max(1.0, bps / 8.0)
        burst = max(MIN_BURST_BYTES, bytesPerSec * BURST_SECONDS)
        tokens = if (wasUnlimited) burst else min(tokens, burst)
        last = nanos()
    }

    @Synchronized
    fun tryConsume(bytes: Int): Boolean {
        if (unlimited) return true
        refill()
        if (tokens < bytes) return false
        tokens -= bytes
        return true
    }

    /** Berapa lama (ns) sampai [bytes] tersedia; 0 bila sudah cukup/tanpa batas. */
    @Synchronized
    fun waitNanos(bytes: Int): Long {
        if (unlimited) return 0
        refill()
        if (tokens >= bytes) return 0
        return ((bytes - tokens) / bytesPerSec * 1e9).toLong().coerceAtLeast(50_000L)
    }

    private fun refill() {
        val t = nanos()
        if (!unlimited) tokens = min(burst, tokens + (t - last) / 1e9 * bytesPerSec)
        last = t
    }

    private companion object {
        const val MIN_BURST_BYTES = 3_000.0
        const val BURST_SECONDS = 0.02
    }
}
