package com.pingguard.app.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max

class DomainTest {
    private fun pred(risk: Int, trend: Trend = Trend.STEADY) = Prediction(30, trend, risk, false)

    @Test fun smoothedLatencyNeverJumpsMoreThanStepLimit() {
        val p = LatencyPredictor()
        val noise = listOf(0L, 2L, -1L, 1L, -2L)
        var prev: Int? = null
        val series = List(30) { 30L + noise[it % 5] } + listOf(400L, 380L, 30L, 31L, 29L, 30L, 30L, 32L)
        for (rtt in series) {
            val s = p.update(rtt).stableMs!!
            prev?.let { assertTrue("loncat $it -> $s", abs(s - it) <= max(2.0, it * 0.10) + 1) }
            prev = s
        }
        assertTrue("stable harus kembali dekat 30, dapat $prev", prev!! < 45)
    }

    @Test fun singleSpikeIsFlaggedButDoesNotMoveStableMuch() {
        val p = LatencyPredictor()
        repeat(30) { p.update(30L + (it % 3)) }
        val r = p.update(300L)
        assertTrue(r.spikeNow)
        assertTrue("stable=${r.stableMs}", r.stableMs!! <= 36)
    }

    @Test fun sustainedRiseRaisesRiskAndTrend() {
        val p = LatencyPredictor()
        repeat(30) { p.update(30L) }
        var last = p.update(30L)
        var rising = false
        for (v in 40L..140L step 10L) { last = p.update(v); if (last.trend == Trend.RISING) rising = true }
        assertTrue(rising)
        assertTrue("risk=${last.spikeRisk}", last.spikeRisk >= 40)
    }

    @Test fun lossRaisesRisk() {
        val p = LatencyPredictor()
        repeat(20) { p.update(30L) }
        var r = p.update(null)
        repeat(4) { r = p.update(null) }
        assertTrue(r.spikeRisk >= 15)
    }

    @Test fun controllerEscalatesFastAndRecoversGradually() {
        val c = StabilityController(1000, 300)
        assertEquals(Stage.WATCH, c.update(pred(80), SignalState.GOOD, 0).stage)
        assertEquals(Stage.PROTECT, c.update(pred(80), SignalState.GOOD, 0).stage)
        repeat(4) { assertEquals(Stage.PROTECT, c.update(pred(5), SignalState.GOOD, 0).stage) }
        assertEquals(Stage.RECOVERING, c.update(pred(5), SignalState.GOOD, 0).stage)

        var lastInterval = 0L
        var steps = 0
        var d = c.update(pred(5), SignalState.GOOD, 0)
        while (d.stage == Stage.RECOVERING && steps < 50) {
            assertTrue("interval harus naik bertahap", d.probeIntervalMs >= lastInterval)
            lastInterval = d.probeIntervalMs
            d = c.update(pred(5), SignalState.GOOD, 0)
            steps++
        }
        assertEquals(Stage.STEADY, d.stage)
        assertTrue("pemulihan harus butuh banyak tick, dapat $steps", steps >= 10)
        assertEquals(1000L, d.probeIntervalMs)
    }

    @Test fun relapseDuringRecoveryReturnsToProtect() {
        val c = StabilityController(1000, 300)
        repeat(2) { c.update(pred(90), SignalState.GOOD, 0) }
        repeat(5) { c.update(pred(5), SignalState.GOOD, 0) }
        assertEquals(Stage.RECOVERING, c.stage)
        c.update(pred(90), SignalState.GOOD, 0)
        assertEquals(Stage.PROTECT, c.update(pred(90), SignalState.GOOD, 0).stage)
    }

    @Test fun weakSignalForcesProtectionAndRecoveryPassesThroughRecovering() {
        val t = SignalTracker()
        var now = 0L
        val seen = mutableListOf<SignalState>()
        for (rssi in listOf(-50, -52, -56, -60, -64, -68, -72, -76, -80, -82, -82, -82)) {
            now += 1000; seen += t.update(rssi, now).state
        }
        assertEquals(SignalState.WEAK, seen.last())
        val back = mutableListOf<SignalState>()
        repeat(30) { back += t.update(-55, (now + (it + 1) * 1000L)).state }
        val firstGood = back.indexOf(SignalState.GOOD)
        assertTrue(firstGood > 0)
        assertTrue(SignalState.RECOVERING in back.subList(0, firstGood))
    }

    @Test fun analyzerFlagsLossAndNeedsMinimumSamples() {
        assertEquals(Quality.UNKNOWN, LatencyAnalyzer.analyze(listOf(30L, 31L)).quality)
        val lossy = List(20) { if (it % 5 == 0) null else 30L }
        assertEquals(Quality.UNSTABLE, LatencyAnalyzer.analyze(lossy).quality)
        assertEquals(Quality.STABLE, LatencyAnalyzer.analyze(List(20) { 30L + it % 2 }).quality)
    }

    @Test fun alertRespectsCooldownAndRequiresProtect() {
        fun report(stage: Stage) = NetworkReport(
            NetworkInfo(1, Transport.WIFI), LatencyStats(10, 30, 20, 40, 5, 0, Quality.STABLE), 30, emptyList(),
            SmartStatus(stage = stage),
        )
        val hot = MonitorState(true, listOf(report(Stage.PROTECT)), listOf(Advice.WIFI_WEAK_SIGNAL))
        assertEquals(Advice.WIFI_WEAK_SIGNAL, AlertPolicy.alertFor(hot, 1_000_000, null))
        assertEquals(null, AlertPolicy.alertFor(hot, 1_000_000, 1_000_000 - 10_000))
        val calm = MonitorState(true, listOf(report(Stage.STEADY)), listOf(Advice.WIFI_WEAK_SIGNAL))
        assertEquals(null, AlertPolicy.alertFor(calm, 1_000_000, null))
    }
}
