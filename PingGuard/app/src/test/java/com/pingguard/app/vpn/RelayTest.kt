package com.pingguard.app.vpn

import com.pingguard.app.domain.RateLimits
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.min

/** Server TCP palsu: mengirim [serverData] lalu EOF (bila [eof]); mencatat semua byte dari klien. */
private class FakeTcp(private val serverData: ByteArray, private val eof: Boolean, private val echo: Boolean = false) : RemoteTcp {
    private var pos = 0
    private val closed = CountDownLatch(1)
    private val echoQ = LinkedBlockingQueue<ByteArray>()
    val received = ByteArrayOutputStream()
    @Volatile var outputShutdown = false

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (echo) {
            val chunk = echoQ.poll(5, TimeUnit.SECONDS) ?: throw IOException("timeout")
            if (chunk.isEmpty()) return -1
            System.arraycopy(chunk, 0, buf, off, chunk.size); return chunk.size
        }
        synchronized(this) {
            if (pos < serverData.size) {
                val n = min(len, serverData.size - pos)
                System.arraycopy(serverData, pos, buf, off, n); pos += n; return n
            }
        }
        if (eof) return -1
        closed.await(10, TimeUnit.SECONDS)
        return -1
    }
    override fun write(buf: ByteArray, off: Int, len: Int) {
        synchronized(received) { received.write(buf, off, len) }
        if (echo) echoQ.add(buf.copyOfRange(off, off + len))
    }
    override fun shutdownOutput() { outputShutdown = true; if (echo) echoQ.add(ByteArray(0)) }
    override fun close() { closed.countDown(); if (echo) echoQ.add(ByteArray(0)) }
    fun receivedBytes(): ByteArray = synchronized(received) { received.toByteArray() }
}

private class FakeUdp(private val echo: Boolean) : RemoteUdp {
    val sent = CopyOnWriteArrayList<ByteArray>()
    private val q = LinkedBlockingQueue<ByteArray>()
    override fun send(buf: ByteArray, off: Int, len: Int) {
        val c = buf.copyOfRange(off, off + len); sent.add(c); if (echo) q.add(c)
    }
    override fun receive(buf: ByteArray): Int {
        val d = q.poll(10, TimeUnit.SECONDS) ?: return -1
        if (d.isEmpty()) return -1
        System.arraycopy(d, 0, buf, 0, d.size); return d.size
    }
    override fun close() { q.add(ByteArray(0)) }
}

private class FakeConnector : RemoteConnector {
    @Volatile var tcpFactory: (Int) -> RemoteTcp = { throw IOException("tidak ada server") }
    val udps = CopyOnWriteArrayList<FakeUdp>()
    @Volatile var udpEcho = true
    override fun connectTcp(ip: ByteArray, port: Int): RemoteTcp = tcpFactory(port)
    override fun openUdp(ip: ByteArray, port: Int): RemoteUdp = FakeUdp(udpEcho).also { udps.add(it) }
}

/** Aplikasi palsu di sisi TUN: tumpukan TCP klien minimal. */
private class FakeApp(private val core: ShapingCore, private val dropFirstData: Boolean = false) {
    val ip = byteArrayOf(10, 0, 0, 2)
    val server = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)
    val inbox = LinkedBlockingQueue<ByteArray>()
    val sink = PacketSink { inbox.add(it) }
    private val port = 40000
    private var isn = 1000L
    private var sndNxt = 0L
    @Volatile private var acked = 0L
    @Volatile private var peerWnd = 0
    private var rcvNxt = 0L
    private var dropped = false
    private val connected = CountDownLatch(1)
    val rst = CountDownLatch(1)
    val fin = CountDownLatch(1)
    val data = ByteArrayOutputStream()
    val udpIn = LinkedBlockingQueue<ByteArray>()
    @Volatile private var run = true

    private val thread = Thread {
        while (run) {
            val p = inbox.poll(100, TimeUnit.MILLISECONDS) ?: continue
            val ip4 = parseIp4(p, p.size) ?: continue
            if (ip4.protocol == PROTO_UDP) { val u = parseUdp(ip4)!!; udpIn.add(p.copyOfRange(u.payloadOff, u.payloadOff + u.payloadLen)); continue }
            val t = parseTcp(ip4) ?: continue
            when {
                t.has(F_RST) -> rst.countDown()
                t.has(F_SYN) -> { rcvNxt = seqAdd(t.seq, 1); acked = t.ack; peerWnd = t.window; send(F_ACK); connected.countDown() }
                else -> {
                    if (t.has(F_ACK)) { acked = t.ack; peerWnd = t.window }
                    if (t.payloadLen > 0) {
                        if (dropFirstData && !dropped) { dropped = true; continue }
                        if (t.seq == rcvNxt) {
                            synchronized(data) { data.write(p, t.payloadOff, t.payloadLen) }
                            rcvNxt = seqAdd(rcvNxt, t.payloadLen)
                        }
                        send(F_ACK)
                    } else if (t.has(F_FIN) && t.seq == rcvNxt) {
                        rcvNxt = seqAdd(rcvNxt, 1); send(F_ACK); fin.countDown()
                    }
                }
            }
        }
    }.apply { isDaemon = true; start() }

    fun stop() { run = false }

    private fun raw(flags: Int, payload: ByteArray? = null, off: Int = 0, len: Int = 0, mss: Int? = null): ByteArray =
        PacketBuilder.tcp(ip, server, port, 443, sndNxt, rcvNxt, flags, 65535, payload, off, len, mss)

    private fun send(flags: Int) { val p = raw(flags); core.onPacket(p, p.size) }

    fun connect(): Boolean {
        sndNxt = isn
        val p = raw(F_SYN, mss = 1360); core.onPacket(p, p.size)
        sndNxt = seqAdd(isn, 1)
        return connected.await(3, TimeUnit.SECONDS)
    }

    fun sendData(bytes: ByteArray) {
        var off = 0
        val start = sndNxt
        while (off < bytes.size) {
            val n = min(1360, bytes.size - off)
            while (seqDiff(sndNxt, acked) + n > peerWnd) TimeUnit.MILLISECONDS.sleep(1)
            val p = raw(F_ACK or F_PSH, bytes, off, n)
            sndNxt = seqAdd(sndNxt, n); off += n
            core.onPacket(p, p.size)
        }
        val deadline = System.nanoTime() + 10_000_000_000L
        while (seqDiff(acked, seqAdd(start, bytes.size)) < 0 && System.nanoTime() < deadline) TimeUnit.MILLISECONDS.sleep(1)
    }

    fun closeApp() { val p = raw(F_FIN or F_ACK); sndNxt = seqAdd(sndNxt, 1); core.onPacket(p, p.size) }

    fun awaitReceived(n: Int, seconds: Long = 10): Boolean {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) { if (synchronized(data) { data.size() } >= n) return true; TimeUnit.MILLISECONDS.sleep(2) }
        return false
    }
    fun receivedBytes(): ByteArray = synchronized(data) { data.toByteArray() }

    fun sendUdp(dport: Int, payload: ByteArray) {
        val p = PacketBuilder.udp(ip, server, 5000, dport, payload, 0, payload.size); core.onPacket(p, p.size)
    }
}

class RelayTest {
    private val env = DefaultFlowEnv()
    private val connector = FakeConnector()
    private var app: FakeApp? = null
    private var core: ShapingCore? = null

    private fun setup(dropFirstData: Boolean = false): Pair<ShapingCore, FakeApp> {
        lateinit var a: FakeApp
        val c = ShapingCore({ a.sink.write(it) }, connector, env)
        a = FakeApp(c, dropFirstData)
        core = c; app = a
        return c to a
    }

    @After fun tearDown() { app?.stop(); core?.close(); env.shutdown() }

    private fun pattern(n: Int) = ByteArray(n) { (it * 31 + 7).toByte() }

    @Test fun handshakeEchoAndGracefulClose() {
        val (_, a) = setup()
        val server = FakeTcp(ByteArray(0), eof = false, echo = true)
        connector.tcpFactory = { server }
        assertTrue(a.connect())
        a.sendData("halo".toByteArray())
        assertTrue(a.awaitReceived(4))
        assertEquals("halo", String(a.receivedBytes()))
        a.closeApp()
        assertTrue("FIN dari server harus diterima", a.fin.await(3, TimeUnit.SECONDS))
        assertTrue(server.outputShutdown)
    }

    @Test fun connectFailureSendsRst() {
        val (_, a) = setup()
        val p = PacketBuilder.tcp(a.ip, a.server, 40000, 443, 1000, 0, F_SYN, 65535, mss = 1360)
        core!!.onPacket(p, p.size)
        assertTrue(a.rst.await(3, TimeUnit.SECONDS))
    }

    @Test fun unshapedDownloadIsCompleteAndIntact() {
        val (_, a) = setup()
        val payload = pattern(500_000)
        connector.tcpFactory = { FakeTcp(payload, eof = true) }
        assertTrue(a.connect())
        assertTrue(a.awaitReceived(payload.size))
        assertArrayEquals(payload, a.receivedBytes())
        assertTrue(a.fin.await(3, TimeUnit.SECONDS))
    }

    @Test fun shapedDownloadFollowsLimit() {
        val (c, a) = setup()
        c.setLimits(RateLimits(null, 800_000))
        val payload = pattern(60_000)
        connector.tcpFactory = { FakeTcp(payload, eof = true) }
        val t0 = System.nanoTime()
        assertTrue(a.connect())
        assertTrue(a.awaitReceived(payload.size))
        val sec = (System.nanoTime() - t0) / 1e9
        println("  unduh 60 KB @ 800 kbps: ${"%.2f".format(sec)} dtk (ideal ~0.55)")
        assertTrue("terlalu cepat: $sec", sec > 0.40)
        assertTrue("terlalu lambat: $sec", sec < 1.2)
        assertArrayEquals(payload, a.receivedBytes())
    }

    @Test fun shapedUploadFollowsLimit() {
        val (c, a) = setup()
        c.setLimits(RateLimits(800_000, null))
        val server = FakeTcp(ByteArray(0), eof = false)
        connector.tcpFactory = { server }
        assertTrue(a.connect())
        val payload = pattern(100_000)
        val t0 = System.nanoTime()
        a.sendData(payload)
        while (server.receivedBytes().size < payload.size && System.nanoTime() - t0 < 10e9) TimeUnit.MILLISECONDS.sleep(2)
        val sec = (System.nanoTime() - t0) / 1e9
        println("  unggah 100 KB @ 800 kbps: ${"%.2f".format(sec)} dtk (ideal ~0.95)")
        assertTrue("terlalu cepat: $sec", sec > 0.75)
        assertTrue("terlalu lambat: $sec", sec < 1.8)
        assertArrayEquals(payload, server.receivedBytes())
    }

    @Test fun limitCanBeChangedMidTransfer() {
        val (c, a) = setup()
        c.setLimits(RateLimits(null, 400_000))
        val payload = pattern(120_000)
        connector.tcpFactory = { FakeTcp(payload, eof = true) }
        assertTrue(a.connect())
        TimeUnit.MILLISECONDS.sleep(300)
        c.setLimits(RateLimits()) // bebas
        assertTrue(a.awaitReceived(payload.size, 3))
        assertArrayEquals(payload, a.receivedBytes())
    }

    @Test fun lostSegmentIsRetransmitted() {
        val (_, a) = setup(dropFirstData = true)
        val payload = pattern(6_000)
        connector.tcpFactory = { FakeTcp(payload, eof = true) }
        assertTrue(a.connect())
        assertTrue(a.awaitReceived(payload.size, 6))
        assertArrayEquals(payload, a.receivedBytes())
    }

    @Test fun dnsUdpIsNeverShaped() {
        val (c, a) = setup()
        c.setLimits(RateLimits(1_000, 1_000))
        repeat(20) { a.sendUdp(53, ByteArray(100)) }
        TimeUnit.MILLISECONDS.sleep(300)
        assertEquals(20, connector.udps.sumOf { it.sent.size })
        var got = 0
        while (a.udpIn.poll(300, TimeUnit.MILLISECONDS) != null) got++
        assertEquals(20, got)
    }

    @Test fun nonDnsUdpIsDroppedWhenOverLimit() {
        val (c, a) = setup()
        c.setLimits(RateLimits(80_000, null)) // 10 KB/s, burst 3000 B
        repeat(20) { a.sendUdp(27015, ByteArray(1000)) }
        TimeUnit.MILLISECONDS.sleep(200)
        val delivered = connector.udps.sumOf { it.sent.size }
        assertTrue("sebagian harus lolos (burst): $delivered", delivered in 1..8)
    }

    @Test fun ratesReflectBackgroundTraffic() {
        val (c, a) = setup()
        c.setLimits(RateLimits(null, 1_600_000))
        val payload = pattern(300_000)
        connector.tcpFactory = { FakeTcp(payload, eof = true) }
        assertTrue(a.connect())
        TimeUnit.MILLISECONDS.sleep(600); c.rates()
        TimeUnit.MILLISECONDS.sleep(600)
        val r = c.rates()
        println("  laju terukur: unduh=${r.downBps / 1000} kbps (batas 1600)")
        assertTrue("down=${r.downBps}", r.downBps in 800_000..2_200_000)
    }
}
