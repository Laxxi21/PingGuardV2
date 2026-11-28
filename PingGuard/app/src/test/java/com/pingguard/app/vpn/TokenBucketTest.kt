package com.pingguard.app.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenBucketTest {
    private var now = 0L
    private fun bucket() = TokenBucket { now }

    @Test fun unlimitedByDefaultAndAfterReset() {
        val b = bucket()
        assertTrue(b.tryConsume(1_000_000))
        b.setRateBps(8_000)
        b.setRateBps(null)
        assertTrue(b.tryConsume(1_000_000))
        assertEquals(0L, b.waitNanos(1_000_000))
    }

    @Test fun startsFullNotEmpty() {
        val b = bucket()
        b.setRateBps(800_000) // 100 KB/s -> burst 3000 B (minimum)
        assertTrue("paket pertama harus langsung lolos", b.tryConsume(1_400))
        assertTrue(b.tryConsume(1_400))
        assertFalse(b.tryConsume(1_400))
    }

    @Test fun refillsAtConfiguredRate() {
        val b = bucket()
        b.setRateBps(800_000) // 100_000 B/s
        assertTrue(b.tryConsume(3_000))
        assertFalse(b.tryConsume(1_000))
        now += 10_000_000L // 10 ms -> 1000 B
        assertTrue(b.tryConsume(1_000))
        assertFalse(b.tryConsume(1))
    }

    @Test fun neverAccumulatesBeyondBurst() {
        val b = bucket()
        b.setRateBps(800_000)
        now += 10_000_000_000L // 10 dtk idle
        assertTrue(b.tryConsume(3_000))
        assertFalse(b.tryConsume(1_000))
    }

    @Test fun waitNanosMatchesDeficit() {
        val b = bucket()
        b.setRateBps(800_000)
        assertTrue(b.tryConsume(3_000))
        assertEquals(10_000_000.0, b.waitNanos(1_000).toDouble(), 50_000.0) // 1000 B @100 KB/s = 10 ms
    }

    @Test fun lowerRateShrinksTokensToNewBurst() {
        val b = bucket()
        b.setRateBps(80_000_000) // burst 200 KB
        b.setRateBps(8_000)      // burst 3000 B
        assertTrue(b.tryConsume(3_000))
        assertFalse(b.tryConsume(1))
    }
}
