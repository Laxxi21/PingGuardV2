package com.pingguard.app.engine

import com.pingguard.app.domain.Advice
import com.pingguard.app.domain.AlertPolicy
import com.pingguard.app.domain.BoostStatus
import com.pingguard.app.domain.LatencyAnalyzer
import com.pingguard.app.domain.LatencyPredictor
import com.pingguard.app.domain.MonitorState
import com.pingguard.app.domain.NetworkAdvisor
import com.pingguard.app.domain.NetworkInfo
import com.pingguard.app.domain.GovernorInput
import com.pingguard.app.domain.NetworkReport
import com.pingguard.app.domain.ProbeTarget
import com.pingguard.app.domain.RateGovernor
import com.pingguard.app.domain.RateLimits
import com.pingguard.app.domain.ShapingStatus
import com.pingguard.app.domain.Posture
import com.pingguard.app.domain.SignalReading
import com.pingguard.app.domain.SignalState
import com.pingguard.app.domain.SignalTracker
import com.pingguard.app.domain.SmartStatus
import com.pingguard.app.domain.Stage
import com.pingguard.app.domain.StabilityController
import com.pingguard.app.domain.Transport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Orkestrasi: satu sesi per jaringan (probe -> prediktor -> pelacak sinyal -> pengendali tahap),
 * lalu menggabungkan semuanya menjadi [MonitorState]. Semua mutasi state lewat [lock], jadi aman
 * walau sesi berjalan di coroutine berbeda.
 */
class MonitorEngine(
    private val networks: NetworkSource,
    private val prober: Prober,
    private val throughput: ThroughputReader,
    private val boost: Boost,
    private val shaper: TrafficShaper = NoShaper,
    private val target: ProbeTarget = ProbeTarget("1.1.1.1", 443),
    private val baseIntervalMs: Long = 1_000L,
    private val minIntervalMs: Long = 300L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Session(var info: NetworkInfo, baseMs: Long, minMs: Long) {
        val predictor = LatencyPredictor()
        val tracker = SignalTracker()
        val controller = StabilityController(baseMs, minMs)
        val history = ArrayDeque<Long?>()
        var report: NetworkReport? = null
    }

    private val lock = Any()
    private val sessions = LinkedHashMap<Long, Session>()
    private val jobs = HashMap<Long, Job>()
    private var scope: CoroutineScope? = null
    private var lastAlertMs: Long? = null
    private var throughputMbps: Double? = null
    private var boostStatus = BoostStatus.OFF
    private val governor = RateGovernor()
    private var shaping = ShapingStatus()

    private val _state = MutableStateFlow(MonitorState())
    val state: StateFlow<MonitorState> = _state.asStateFlow()
    private val _alerts = MutableSharedFlow<Advice>(extraBufferCapacity = 4)
    val alerts: SharedFlow<Advice> = _alerts.asSharedFlow()

    fun start() {
        val s = synchronized(lock) {
            if (scope != null) return
            CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scope = it }
        }
        _state.value = _state.value.copy(running = true)
        s.launch { networks.observe().collect { reconcile(s, it) } }
        s.launch {
            while (isActive) {
                delay(THROUGHPUT_PERIOD_MS)
                synchronized(lock) {
                    throughputMbps = throughput.sampleMbps()
                    publishLocked()
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            scope?.cancel()
            scope = null
            sessions.clear()
            jobs.clear()
            throughputMbps = null
            lastAlertMs = null
            boost.release()
            boostStatus = BoostStatus.OFF
            releaseShapingLocked()
            _state.value = MonitorState()
        }
    }

    private fun reconcile(s: CoroutineScope, list: List<NetworkInfo>) = synchronized(lock) {
        if (scope !== s) return@synchronized
        val ids = list.map { it.id }.toSet()
        for (id in jobs.keys.filter { it !in ids }) {
            jobs.remove(id)?.cancel()
            sessions.remove(id)
        }
        for (info in list) {
            val existing = sessions[info.id]
            if (existing != null) {
                existing.info = info
            } else {
                sessions[info.id] = Session(info, baseIntervalMs, minIntervalMs)
                jobs[info.id] = s.launch { runSession(info.id) }
            }
        }
        publishLocked()
    }

    private suspend fun runSession(id: Long) {
        while (currentCoroutineContext().isActive) {
            val info = networks.infoOf(id) ?: return
            val rtt = prober.probe(id, target, PROBE_TIMEOUT_MS)
            val wait = record(id, info, rtt) ?: return
            delay(wait)
        }
    }

    /** Mencatat satu sampel dan mengembalikan jeda probe berikutnya (null = sesi sudah dihapus). */
    private fun record(id: Long, info: NetworkInfo, rtt: Long?): Long? = synchronized(lock) {
        val s = sessions[id] ?: return null
        s.info = info
        s.history.addLast(rtt)
        if (s.history.size > HISTORY_SIZE) s.history.removeFirst()

        val stats = LatencyAnalyzer.analyze(s.history.toList())
        val prediction = s.predictor.update(rtt)
        val signal = if (info.transport == Transport.WIFI) {
            s.tracker.update(info.rssiDbm, now())
        } else {
            SignalReading(SignalState.UNKNOWN, null)
        }
        val decision = s.controller.update(prediction, signal.state, stats.lossPercent)
        s.report = NetworkReport(
            info = info,
            stats = stats,
            lastRttMs = rtt,
            history = s.history.toList(),
            smart = SmartStatus(
                stableMs = prediction.stableMs,
                trend = prediction.trend,
                spikeRisk = prediction.spikeRisk,
                signal = signal.state,
                signalSlopeDbPer10s = signal.slopeDbPer10s,
                stage = decision.stage,
                recoveryPercent = decision.recoveryPercent,
                queueDelayMs = prediction.queueDelayMs,
            ),
        )
        stepShapingLocked()
        publishLocked()
        decision.probeIntervalMs
    }

    /**
     * Pengatur laju memakai kondisi terburuk di antara jaringan terukur: trafik latar bisa lewat
     * jaringan mana pun, dan antrean di salah satunya sudah cukup untuk merusak ping game.
     */
    private fun stepShapingLocked() {
        if (!shaper.active) {
            if (shaping.posture != Posture.OFF) { governor.reset(); shaping = ShapingStatus() }
            return
        }
        val reports = sessions.values.mapNotNull { it.report }
        if (reports.isEmpty()) return
        val rates = shaper.rates()
        val signal = when {
            reports.any { it.smart.signal == SignalState.WEAK } -> SignalState.WEAK
            reports.any { it.smart.signal == SignalState.DEGRADING } -> SignalState.DEGRADING
            else -> SignalState.GOOD
        }
        val stage = reports.map { it.smart.stage }.maxByOrNull(::severity) ?: Stage.STEADY
        val out = governor.update(
            GovernorInput(reports.maxOf { it.smart.queueDelayMs }, stage, signal, rates.upBps, rates.downBps),
            now(),
        )
        shaper.apply(out.limits)
        shaping = ShapingStatus(out.posture, out.limits, rates.upBps, rates.downBps)
    }

    private fun releaseShapingLocked() {
        governor.reset()
        if (shaper.active) shaper.apply(RateLimits())
        shaping = ShapingStatus()
    }

    private fun severity(s: Stage) = when (s) {
        Stage.PROTECT -> 3
        Stage.WATCH -> 2
        Stage.RECOVERING -> 1
        Stage.STEADY -> 0
    }

    private fun publishLocked() {
        val reports = sessions.values.mapNotNull { it.report }.sortedBy { it.info.transport }
        val advice = NetworkAdvisor.advise(reports, throughputMbps)
        // Mode Wi-Fi latensi rendah ditahan selama tahap apa pun selain STEADY, termasuk RECOVERING,
        // jadi dilepas baru setelah pemulihan selesai (bukan mendadak).
        val needsBoost = reports.any { it.smart.stage != Stage.STEADY }
        boostStatus = boost.apply(needsBoost, reports.any { it.info.transport == Transport.WIFI })
        val next = MonitorState(true, reports, advice, boostStatus, throughputMbps, shaping)
        AlertPolicy.alertFor(next, now(), lastAlertMs)?.let {
            lastAlertMs = now()
            _alerts.tryEmit(it)
        }
        _state.value = next
    }

    private companion object {
        const val PROBE_TIMEOUT_MS = 1_500
        const val HISTORY_SIZE = 30
        const val THROUGHPUT_PERIOD_MS = 2_000L
    }
}
