package com.pingguard.app.engine

import com.pingguard.app.domain.BoostStatus
import com.pingguard.app.domain.NetworkInfo
import com.pingguard.app.domain.Posture
import com.pingguard.app.domain.ProbeTarget
import com.pingguard.app.domain.RateLimits
import com.pingguard.app.domain.Transport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class MonitorEngineShapingTest {
    private val clock = AtomicLong(0)

    private class FakeShaper(override var active: Boolean = true) : TrafficShaper {
        val applied = CopyOnWriteArrayList<RateLimits>()
        override fun apply(limits: RateLimits) { applied.add(limits) }
        override fun rates() = TrafficRates(500_000, 8_000_000)
    }

    private val source = object : NetworkSource {
        private val info = NetworkInfo(1, Transport.CELLULAR)
        override fun observe(): Flow<List<NetworkInfo>> = flowOf(listOf(info))
        override fun infoOf(id: Long): NetworkInfo? = info
    }
    private val throughput = object : ThroughputReader { override fun sampleMbps(): Double? = 8.0 }
    private val boost = object : Boost {
        override fun apply(active: Boolean, wifiPresent: Boolean) = BoostStatus.OFF
        override fun release() {}
    }

    /** RTT 30 ms; naik ke 140 ms selama batas unduh belum dipasang (meniru bufferbloat). */
    private fun prober(shaper: FakeShaper, congestAfter: Int) = object : Prober {
        var n = 0
        override suspend fun probe(networkId: Long, target: ProbeTarget, timeoutMs: Int): Long? {
            clock.addAndGet(1_000)
            n++
            val limited = shaper.applied.lastOrNull()?.downBps != null
            return if (n > congestAfter && !limited) 140 else 30
        }
    }

    private fun engine(shaper: TrafficShaper, p: Prober) = MonitorEngine(
        networks = source, prober = p, throughput = throughput, boost = boost, shaper = shaper,
        baseIntervalMs = 5, minIntervalMs = 2, now = { clock.get() },
    )

    @Test fun congestionInstallsLimitsAndStopReleasesThem() = runBlocking {
        val shaper = FakeShaper()
        val e = engine(shaper, prober(shaper, congestAfter = 40))
        e.start()
        var limited = false
        for (i in 0 until 400) { // maks ~4 dtk
            delay(10)
            if (shaper.applied.any { it.downBps != null }) { limited = true; break }
        }
        val st = e.state.value
        assertTrue("batas harus dipasang saat delay antrean naik", limited)
        assertEquals(Posture.NORMAL, st.shaping.posture)
        assertNotNull(st.shaping.limits.downBps)
        assertEquals(8_000_000L, st.shaping.downBps)
        e.stop()
        assertEquals(RateLimits(), shaper.applied.last())
        assertEquals(Posture.OFF, e.state.value.shaping.posture)
    }

    @Test fun inactiveShaperNeverReceivesLimits() = runBlocking {
        val shaper = FakeShaper(active = false)
        val e = engine(shaper, prober(shaper, congestAfter = 40))
        e.start()
        delay(600)
        val st = e.state.value
        e.stop()
        assertTrue(shaper.applied.isEmpty() || shaper.applied.all { it == RateLimits() })
        assertEquals(Posture.OFF, st.shaping.posture)
    }
}
