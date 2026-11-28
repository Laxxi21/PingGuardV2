package com.pingguard.app.vpn

import com.pingguard.app.domain.RateLimits
import com.pingguard.app.engine.TrafficRates
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Implementasi [FlowEnv] sungguhan: kolam thread daemon + penjadwal satu thread. */
class DefaultFlowEnv : FlowEnv {
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "pg-flow").apply { isDaemon = true } }
    private val timer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "pg-timer").apply { isDaemon = true } }

    override fun execute(task: Runnable) { pool.execute(task) }
    override fun schedule(delayNanos: Long, task: Runnable) {
        // Tugas jadwal selalu cepat (hanya mengambil kunci lalu kembali); kerja berat tetap di [pool].
        timer.schedule(task, delayNanos.coerceAtLeast(0), TimeUnit.NANOSECONDS)
    }
    override fun nanos(): Long = System.nanoTime()
    fun shutdown() { pool.shutdownNow(); timer.shutdownNow() }
}

/**
 * Inti pembatas: menerima paket IPv4 mentah dari TUN, menjalankan relay TCP/UDP userspace, dan
 * membatasi laju lewat dua token bucket (unggah/unduh) yang dipakai bersama semua aliran.
 * UDP selain DNS (port 53) dibuang bila melebihi batas; DNS dibiarkan agar pencarian nama tetap cepat.
 */
internal class ShapingCore(
    private val sink: PacketSink,
    private val connector: RemoteConnector,
    private val env: FlowEnv,
) {
    private data class TcpKey(val appIp: Int, val appPort: Int, val dstIp: Int, val dstPort: Int)
    private data class UdpKey(val appPort: Int, val dstIp: Int, val dstPort: Int)

    private class UdpFlow(val remote: RemoteUdp, val appIp: ByteArray, val appPort: Int, val dstIp: ByteArray, val dstPort: Int) {
        @Volatile var lastActive = 0L
    }

    private val up = TokenBucket(env::nanos)
    private val down = TokenBucket(env::nanos)
    private val counters = Counters()
    private val tcpFlows = ConcurrentHashMap<TcpKey, TcpFlow>()
    private val udpFlows = ConcurrentHashMap<UdpKey, UdpFlow>()
    @Volatile private var closed = false

    private var lastRateNanos = env.nanos()
    private var lastUpBytes = 0L
    private var lastDownBytes = 0L
    private var smoothUp = 0.0
    private var smoothDown = 0.0

    init { scheduleSweep() }

    fun setLimits(limits: RateLimits) {
        up.setRateBps(limits.upBps)
        down.setRateBps(limits.downBps)
    }

    /** Laju terhaluskan (bps) sejak panggilan sebelumnya; dipanggil paling sering tiap 500 ms. */
    @Synchronized
    fun rates(): TrafficRates {
        val now = env.nanos()
        val dt = (now - lastRateNanos) / 1e9
        if (dt >= 0.5) {
            val u = counters.upBytes.get(); val d = counters.downBytes.get()
            smoothUp += RATE_ALPHA * ((u - lastUpBytes) * 8 / dt - smoothUp)
            smoothDown += RATE_ALPHA * ((d - lastDownBytes) * 8 / dt - smoothDown)
            lastUpBytes = u; lastDownBytes = d; lastRateNanos = now
        }
        return TrafficRates(smoothUp.toLong(), smoothDown.toLong())
    }

    /** Dipanggil dari thread pembaca TUN. [buf] boleh dipakai ulang setelah kembali. */
    fun onPacket(buf: ByteArray, len: Int) {
        if (closed) return
        val ip = parseIp4(buf, len) ?: return
        when (ip.protocol) {
            PROTO_TCP -> onTcp(ip)
            PROTO_UDP -> onUdp(ip)
            else -> Unit // ICMP dll. tidak diteruskan
        }
    }

    private fun onTcp(ip: Ip4) {
        val t = parseTcp(ip) ?: return
        // Salin payload: [buf] milik pembaca TUN dan akan ditimpa paket berikutnya.
        val copy = Tcp(t.srcPort, t.dstPort, t.seq, t.ack, t.flags, t.window, 0, t.payloadLen, t.mss,
            ip.buf.copyOfRange(t.payloadOff, t.payloadOff + t.payloadLen))
        val key = TcpKey(addr(ip.src), t.srcPort, addr(ip.dst), t.dstPort)
        var flow = tcpFlows[key]
        if (flow == null) {
            if (!(t.has(F_SYN) && !t.has(F_ACK))) {
                if (!t.has(F_RST)) sink.write(PacketBuilder.tcp(ip.dst, ip.src, t.dstPort, t.srcPort,
                    if (t.has(F_ACK)) t.ack else 0, seqAdd(t.seq, t.payloadLen + if (t.has(F_SYN) || t.has(F_FIN)) 1 else 0), F_RST or F_ACK, 0))
                return
            }
            val created = TcpFlow(ip.src, t.srcPort, ip.dst, t.dstPort, env, sink, connector, up, down, counters) {
                tcpFlows.remove(key, it)
            }
            flow = tcpFlows.putIfAbsent(key, created) ?: created
        }
        if (t.has(F_SYN) && !t.has(F_ACK)) flow.onSyn(copy) else flow.onSegment(copy)
    }

    private fun onUdp(ip: Ip4) {
        val u = parseUdp(ip) ?: return
        val shaped = u.dstPort != DNS_PORT
        if (shaped && !up.tryConsume(u.payloadLen)) return // di atas batas: buang
        val key = UdpKey(u.srcPort, addr(ip.dst), u.dstPort)
        var flow = udpFlows[key]
        if (flow == null) {
            val remote = try { connector.openUdp(ip.dst, u.dstPort) } catch (e: Exception) { return }
            val created = UdpFlow(remote, ip.src, u.srcPort, ip.dst, u.dstPort)
            val prev = udpFlows.putIfAbsent(key, created)
            if (prev != null) { remote.close(); flow = prev } else {
                flow = created
                env.execute { udpReader(key, created, shaped) }
            }
        }
        flow.lastActive = env.nanos()
        try { flow.remote.send(ip.buf, u.payloadOff, u.payloadLen) } catch (e: Exception) { closeUdp(key, flow) }
        if (shaped) counters.upBytes.addAndGet(u.payloadLen.toLong())
    }

    private fun udpReader(key: UdpKey, f: UdpFlow, shaped: Boolean) {
        val buf = ByteArray(2048)
        while (!closed) {
            val n = try { f.remote.receive(buf) } catch (e: Exception) { -1 }
            if (n < 0) break
            f.lastActive = env.nanos()
            if (shaped && !down.tryConsume(n)) continue // di atas batas: buang
            if (shaped) counters.downBytes.addAndGet(n.toLong())
            sink.write(PacketBuilder.udp(f.dstIp, f.appIp, f.dstPort, f.appPort, buf, 0, n))
        }
        closeUdp(key, f)
    }

    private fun closeUdp(key: UdpKey, f: UdpFlow) {
        udpFlows.remove(key, f)
        try { f.remote.close() } catch (_: Exception) { }
    }

    private fun scheduleSweep() {
        env.schedule(SWEEP_NANOS) {
            if (closed) return@schedule
            val now = env.nanos()
            tcpFlows.values.forEach { it.expireIfIdle(now, TCP_IDLE_NANOS) }
            for ((k, f) in udpFlows) {
                val idle = if (k.dstPort == DNS_PORT) DNS_IDLE_NANOS else UDP_IDLE_NANOS
                if (now - f.lastActive > idle) closeUdp(k, f)
            }
            scheduleSweep()
        }
    }

    fun close() {
        closed = true
        tcpFlows.values.forEach { it.shutdown() }
        udpFlows.forEach { (k, f) -> closeUdp(k, f) }
        tcpFlows.clear()
    }

    private fun addr(b: ByteArray) = (u16(b, 0) shl 16) or u16(b, 2)

    private companion object {
        const val DNS_PORT = 53
        const val RATE_ALPHA = 0.5
        const val SWEEP_NANOS = 10_000_000_000L
        const val TCP_IDLE_NANOS = 300_000_000_000L
        const val UDP_IDLE_NANOS = 60_000_000_000L
        const val DNS_IDLE_NANOS = 10_000_000_000L
    }
}
