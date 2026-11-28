package com.pingguard.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

/**
 * Simulasi tertutup: link dengan kapasitas tetap + trafik latar rakus (model fluida dengan antrean
 * tetap seperti bufferbloat) -> LatencyPredictor -> StabilityController -> RateGovernor -> batas laju.
 */
class GovernorLoopTest {
    private class Result(
        val maxDelayAfter: Int,
        val meanDelayAfter: Double,
        val meanMbpsAfter: Double,
        val limitAt: Map<Int, RateLimits>,
        val posture: Map<Int, Posture>,
    )

    private fun simulate(
        seconds: Int,
        capacityBps: Double,
        demandBps: Double,
        weak: (Int) -> Boolean = { false },
        settleAfter: Int = 60,
    ): Result {
        val predictor = LatencyPredictor()
        val controller = StabilityController(1_000, 300)
        val governor = RateGovernor()
        var limits = RateLimits()
        var queueSec = 0.0           // delay antrean dalam detik
        val maxQueueSec = 0.30
        var maxDelay = 0; var sumDelay = 0.0; var sumMbps = 0.0; var n = 0
        val limitAt = HashMap<Int, RateLimits>(); val posture = HashMap<Int, Posture>()
        var upBps = 0L; var downBps = 0L

        for (t in 0 until seconds) {
            val capDown = limits.downBps?.toDouble() ?: Double.MAX_VALUE
            val arrival = min(demandBps, capDown)
            downBps = min(arrival, capacityBps).toLong()
            upBps = (downBps / 10)
            queueSec = if (arrival >= capacityBps * 0.98) min(maxQueueSec, queueSec + 0.12)
            else max(0.0, queueSec - (capacityBps - arrival) / capacityBps * 0.5)

            val rtt = (30 + queueSec * 1000 + (t % 3)).toLong()
            val pred = predictor.update(rtt)
            val signal = if (weak(t)) SignalState.WEAK else SignalState.GOOD
            val decision = controller.update(pred, signal, 0)
            val out = governor.update(
                GovernorInput(pred.queueDelayMs, decision.stage, signal, upBps, downBps), t * 1_000L,
            )
            limits = out.limits
            limitAt[t] = limits; posture[t] = out.posture
            if (t >= settleAfter) {
                maxDelay = max(maxDelay, pred.queueDelayMs)
                sumDelay += pred.queueDelayMs; sumMbps += downBps / 1e6; n++
            }
        }
        return Result(maxDelay, sumDelay / n, sumMbps / n, limitAt, posture)
    }

    @Test fun idleTrafficIsNeverLimited() {
        val r = simulate(120, 20e6, 1e6)
        assertTrue(r.limitAt.values.all { it.upBps == null && it.downBps == null })
    }

    @Test fun greedyBackgroundTrafficGetsDelayBoundedAndKeepsThroughput() {
        val r = simulate(300, 20e6, 100e6, settleAfter = 120)
        println("  stabil: delay maks=${r.maxDelayAfter} ms, rata-rata=${"%.1f".format(r.meanDelayAfter)} ms, throughput=${"%.1f".format(r.meanMbpsAfter)} Mbps")
        assertTrue("delay maks ${r.maxDelayAfter}", r.maxDelayAfter <= 70)
        assertTrue("delay rata-rata ${r.meanDelayAfter}", r.meanDelayAfter < 15.0)
        assertTrue("throughput ${r.meanMbpsAfter}", r.meanMbpsAfter > 8.0)
    }

    @Test fun weakSignalClampsLimitsThenRecovers() {
        val r = simulate(400, 20e6, 100e6, weak = { it in 150..210 })
        for (t in 160..210) {
            val l = r.limitAt[t]!!
            assertTrue("t=$t down=${l.downBps}", l.downBps != null && l.downBps!! <= 1_000_000)
            assertTrue("t=$t up=${l.upBps}", l.upBps != null && l.upBps!! <= 256_000)
            assertEquals(Posture.WEAK_SIGNAL, r.posture[t])
        }
        assertEquals(Posture.NORMAL, r.posture[300])
        val after = r.limitAt[399]!!.downBps
        println("  pemulihan: batas dtk260=${r.limitAt[260]!!.downBps}, dtk399=$after")
        assertTrue("pemulihan harus bertahap", (r.limitAt[215]!!.downBps ?: Long.MAX_VALUE) < 2_000_000)
        assertTrue("batas harus naik lagi", after == null || after > 3_000_000)
    }

    @Test fun limitsNeverDropBelowFloor() {
        val r = simulate(200, 2e6, 100e6)
        assertTrue(r.limitAt.values.all { (it.downBps ?: Long.MAX_VALUE) >= 128_000 })
        assertNotNull(r.limitAt[199])
    }

    @Test fun governorIgnoresCallsFasterThanStep() {
        val g = RateGovernor()
        val i = GovernorInput(200, Stage.PROTECT, SignalState.GOOD, 5_000_000, 10_000_000)
        val a = g.update(i, 0).limits
        val b = g.update(i, 100).limits
        assertEquals(a, b)
        assertNotNull(a.downBps)
        g.reset()
        assertNull(g.update(i.copy(queueDelayMs = 0, stage = Stage.STEADY), 0).limits.downBps)
    }

    @Test fun predictorQueueDelayUsesLongFloor() {
        val p = LatencyPredictor()
        repeat(240) { p.update(30L) }
        var last = p.update(30L)
        assertEquals(0, last.queueDelayMs)
        repeat(60) { last = p.update(80L) }
        assertTrue("queueDelay=${last.queueDelayMs}", last.queueDelayMs in 40..55)
    }
}
