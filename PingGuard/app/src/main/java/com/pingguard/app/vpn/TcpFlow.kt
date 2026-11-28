package com.pingguard.app.vpn

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min

internal class Counters {
    val upBytes = AtomicLong()
    val downBytes = AtomicLong()
}

/** Buffer melingkar byte dengan kapasitas tetap. */
internal class ByteRing(private val capacity: Int) {
    private val a = ByteArray(capacity)
    private var head = 0
    var size = 0
        private set
    val free: Int get() = capacity - size

    fun put(src: ByteArray, off: Int, len: Int): Int {
        val n = min(len, free)
        var tail = (head + size) % capacity
        var done = 0
        while (done < n) {
            val chunk = min(n - done, capacity - tail)
            System.arraycopy(src, off + done, a, tail, chunk)
            done += chunk; tail = (tail + chunk) % capacity
        }
        size += n
        return n
    }

    /** Salin [len] byte mulai [from] byte dari kepala, tanpa membuangnya. */
    fun peek(from: Int, dst: ByteArray, off: Int, len: Int) {
        var pos = (head + from) % capacity
        var done = 0
        while (done < len) {
            val chunk = min(len - done, capacity - pos)
            System.arraycopy(a, pos, dst, off + done, chunk)
            done += chunk; pos = (pos + chunk) % capacity
        }
    }

    fun drop(n: Int) { head = (head + n) % capacity; size -= n }
}

/**
 * Satu koneksi TCP aplikasi <-> server nyata, dengan tumpukan TCP minimal di sisi aplikasi.
 *
 * Pembatasan:
 *  - Unggah: data dari aplikasi masuk [upBuf]; jendela terima yang diiklankan = ruang kosong buffer.
 *    Penulis ke server hanya mengosongkan buffer sesuai token bucket, sehingga jendela mengecil dan
 *    TCP aplikasi sendiri yang melambat (backpressure), bukan paket yang dibuang.
 *  - Unduh: pembaca server hanya membaca bila [downBuf] punya ruang; segmen ke aplikasi keluar sesuai
 *    token bucket. Soket server yang penuh membuat server melambat (antrean di jalur nyata tetap kecil).
 * Penerimaan ulang: go-back-N dengan RTO eksponensial (tun lokal nyaris tak pernah membuang paket).
 */
internal class TcpFlow(
    private val appIp: ByteArray, private val appPort: Int,
    private val dstIp: ByteArray, private val dstPort: Int,
    private val env: FlowEnv, private val sink: PacketSink, private val connector: RemoteConnector,
    private val upBucket: TokenBucket, private val downBucket: TokenBucket,
    private val counters: Counters, private val onClosed: (TcpFlow) -> Unit,
) {
    private enum class St { NEW, CONNECTING, OPEN, CLOSED }

    private val lock = ReentrantLock()
    private val writerCond = lock.newCondition()
    private val readerCond = lock.newCondition()

    private var st = St.NEW
    @Volatile private var closedFlag = false
    @Volatile var lastActiveNanos = env.nanos()
        private set

    private var remote: RemoteTcp? = null
    private var appIsn = 0L
    private var rcvNxt = 0L
    private var iss = 0L
    private var sndUna = 0L
    private var sndNxt = 0L
    private var sndMax = 0L
    private var downBase = 0L
    private var appWnd = 0
    private var mss = DEFAULT_MSS
    private var lastAdvWnd = 0

    private val upBuf = ByteRing(UP_CAP)
    private val downBuf = ByteRing(DOWN_CAP)
    private var appFin = false
    private var writerDone = false
    private var remoteEof = false
    private var finEver = false
    private var finSent = false
    private var finSeq = 0L
    private var finAcked = false

    private var rtoNanos = RTO_INITIAL_NANOS
    private var lastProgress = 0L
    private var rtoArmed = false
    private var pumpScheduled = false

    // ---------------------------------------------------------------- dari aplikasi

    fun onSyn(t: Tcp): Unit = lock.withLock<Unit> {
        touch()
        when (st) {
            St.NEW -> {
                appIsn = t.seq; rcvNxt = seqAdd(appIsn, 1)
                iss = (System.nanoTime() and SEQ_MASK)
                appWnd = t.window
                mss = min(t.mss ?: 536, DEFAULT_MSS).coerceAtLeast(256)
                st = St.CONNECTING
                env.execute { connect() }
            }
            St.OPEN -> if (t.seq == appIsn) sendSynAck()
            else -> Unit
        }
    }

    fun onSegment(t: Tcp): Unit = lock.withLock<Unit> {
        touch()
        if (st == St.CLOSED || st == St.NEW) return@withLock
        if (t.has(F_RST)) { closeLocked(); return@withLock }
        if (t.has(F_SYN)) { if (st == St.OPEN && t.seq == appIsn) sendSynAck(); return@withLock }
        if (st != St.OPEN) return@withLock

        if (t.has(F_ACK)) processAck(t.ack, t.window)

        var needAck = false
        if (t.payloadLen > 0 || t.has(F_FIN)) {
            needAck = true
            val dataEnd = seqAdd(t.seq, t.payloadLen)
            if (seqDiff(t.seq, rcvNxt) <= 0) {
                val skip = max(0, seqDiff(rcvNxt, t.seq))
                val toAccept = max(0, t.payloadLen - skip)
                val take = if (toAccept > 0) upBuf.put(t.buf, t.payloadOff + skip, toAccept) else 0
                if (take > 0) { rcvNxt = seqAdd(rcvNxt, take); writerCond.signalAll() }
                if (t.has(F_FIN) && take == toAccept && rcvNxt == dataEnd && !appFin) {
                    rcvNxt = seqAdd(rcvNxt, 1); appFin = true; writerCond.signalAll()
                }
            } // else: ada celah -> ACK duplikat di bawah
        }
        if (needAck) sendAck()
        pump()
        maybeFinishLocked()
    }

    fun expireIfIdle(nowNanos: Long, idleNanos: Long) {
        if (nowNanos - lastActiveNanos > idleNanos) lock.withLock { closeLocked(sendRst = true) }
    }

    fun shutdown(): Unit = lock.withLock<Unit> { closeLocked(sendRst = false) }

    // ---------------------------------------------------------------- koneksi

    private fun connect() {
        val r = try {
            connector.connectTcp(dstIp, dstPort)
        } catch (e: IOException) {
            lock.withLock { if (st == St.CONNECTING) { sendRstToApp(); closeLocked() } }
            return
        }
        var ok = false
        lock.withLock {
            if (st == St.CONNECTING) {
                remote = r
                st = St.OPEN
                sndUna = seqAdd(iss, 1); sndNxt = sndUna; sndMax = sndUna; downBase = sndUna
                lastProgress = env.nanos()
                sendSynAck()
                ok = true
            }
        }
        if (!ok) { try { r.close() } catch (_: Exception) { }; return }
        env.execute { readerLoop(r) }
        env.execute { writerLoop(r) }
    }

    // ---------------------------------------------------------------- unduh (server -> aplikasi)

    private fun readerLoop(r: RemoteTcp) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val room = lock.withLock {
                while (true) {
                    if (closedFlag) return
                    if (downBuf.free > 0) break
                    readerCond.await()
                }
                min(downBuf.free, buf.size)
            }
            val n = try { r.read(buf, 0, room) } catch (e: IOException) {
                lock.withLock { if (st == St.OPEN) { sendRstToApp(); closeLocked() } }
                return
            }
            lock.withLock {
                if (closedFlag) return
                if (n < 0) { remoteEof = true; pump(); return }
                downBuf.put(buf, 0, n)
                pump()
            }
        }
    }

    /** Kirim segmen ke aplikasi sebanyak jendela + token mengizinkan. Dipanggil dengan kunci dipegang. */
    private fun pump() {
        while (st == St.OPEN) {
            val inflight = seqDiff(sndNxt, sndUna)
            val offset = seqDiff(sndNxt, downBase)
            val avail = downBuf.size - offset
            if (avail > 0) {
                val room = min(appWnd, CWND) - inflight
                if (room <= 0) return
                val n = min(min(avail, room), mss)
                if (n < mss && n < avail && inflight > 0) return // tunggu ACK, hindari segmen kecil
                if (!downBucket.tryConsume(n)) { schedulePump(downBucket.waitNanos(n)); return }
                val seg = ByteArray(n)
                downBuf.peek(offset, seg, 0, n)
                if (inflight == 0) lastProgress = env.nanos()
                sink.write(PacketBuilder.tcp(dstIp, appIp, dstPort, appPort, sndNxt, rcvNxt, F_ACK or F_PSH, advWindow(), seg, 0, n))
                sndNxt = seqAdd(sndNxt, n)
                if (seqDiff(sndNxt, sndMax) > 0) sndMax = sndNxt
                counters.downBytes.addAndGet(n.toLong())
                armRto()
            } else if (remoteEof && !finSent && offset == downBuf.size && !finAcked) {
                if (!finEver) { finEver = true; finSeq = sndNxt }
                if (inflight == 0) lastProgress = env.nanos()
                sink.write(PacketBuilder.tcp(dstIp, appIp, dstPort, appPort, finSeq, rcvNxt, F_FIN or F_ACK, advWindow()))
                finSent = true
                sndNxt = seqAdd(finSeq, 1)
                if (seqDiff(sndNxt, sndMax) > 0) sndMax = sndNxt
                armRto()
                return
            } else return
        }
    }

    private fun schedulePump(waitNanos: Long) {
        if (pumpScheduled) return
        pumpScheduled = true
        env.schedule(min(waitNanos, MAX_PUMP_WAIT_NANOS)) {
            lock.withLock { pumpScheduled = false; if (st == St.OPEN) pump() }
        }
    }

    private fun processAck(ack: Long, wnd: Int) {
        appWnd = wnd
        if (seqDiff(ack, sndUna) <= 0 || seqDiff(ack, sndMax) > 0) return
        val acked = seqDiff(ack, downBase).coerceIn(0, downBuf.size)
        if (acked > 0) { downBuf.drop(acked); downBase = seqAdd(downBase, acked); readerCond.signalAll() }
        if (finEver && ack == seqAdd(finSeq, 1)) finAcked = true
        sndUna = ack
        if (seqDiff(sndNxt, sndUna) < 0) sndNxt = sndUna
        lastProgress = env.nanos()
        rtoNanos = RTO_INITIAL_NANOS
    }

    private fun armRto() {
        if (rtoArmed) return
        rtoArmed = true
        env.schedule(rtoNanos) { onRto() }
    }

    private fun onRto(): Unit = lock.withLock<Unit> {
        rtoArmed = false
        if (st != St.OPEN || seqDiff(sndMax, sndUna) <= 0) return@withLock
        if (env.nanos() - lastProgress >= rtoNanos) {
            sndNxt = sndUna // go-back-N
            if (finSent && !finAcked) finSent = false
            rtoNanos = min(rtoNanos * 2, RTO_MAX_NANOS)
            lastProgress = env.nanos()
            pump()
        }
        if (seqDiff(sndMax, sndUna) > 0) armRto()
    }

    // ---------------------------------------------------------------- unggah (aplikasi -> server)

    private fun writerLoop(r: RemoteTcp) {
        val tmp = ByteArray(mss)
        while (true) {
            val n = lock.withLock {
                while (true) {
                    if (closedFlag) return
                    if (upBuf.size > 0) break
                    if (appFin) { writerDone = true; maybeFinishLocked(); break }
                    writerCond.await()
                }
                if (upBuf.size == 0) -1 else min(upBuf.size, tmp.size).also { upBuf.peek(0, tmp, 0, it) }
            }
            if (n < 0) { try { r.shutdownOutput() } catch (_: Exception) { }; return }
            while (!upBucket.tryConsume(n)) {
                if (closedFlag) return
                TimeUnit.NANOSECONDS.sleep(min(upBucket.waitNanos(n), 50_000_000L).coerceAtLeast(100_000L))
            }
            try { r.write(tmp, 0, n) } catch (e: IOException) {
                lock.withLock { if (st == St.OPEN) { sendRstToApp(); closeLocked() } }
                return
            }
            counters.upBytes.addAndGet(n.toLong())
            lock.withLock {
                if (closedFlag) return
                upBuf.drop(n)
                if (lastAdvWnd < mss || upBuf.free - lastAdvWnd >= 2 * mss) sendAck()
            }
        }
    }

    // ---------------------------------------------------------------- paket ke aplikasi

    private fun advWindow() = min(65535, upBuf.free)

    private fun sendAck() {
        lastAdvWnd = advWindow()
        sink.write(PacketBuilder.tcp(dstIp, appIp, dstPort, appPort, sndNxt, rcvNxt, F_ACK, lastAdvWnd))
    }

    private fun sendSynAck() {
        lastAdvWnd = advWindow()
        sink.write(PacketBuilder.tcp(dstIp, appIp, dstPort, appPort, iss, rcvNxt, F_SYN or F_ACK, lastAdvWnd, mss = DEFAULT_MSS))
    }

    private fun sendRstToApp() {
        sink.write(PacketBuilder.tcp(dstIp, appIp, dstPort, appPort, sndNxt, rcvNxt, F_RST or F_ACK, 0))
    }

    // ---------------------------------------------------------------- penutupan

    private fun maybeFinishLocked() {
        if (st == St.OPEN && finAcked && appFin && writerDone) closeLocked()
    }

    private fun closeLocked(sendRst: Boolean = false) {
        if (st == St.CLOSED) return
        if (sendRst && st == St.OPEN) sendRstToApp()
        st = St.CLOSED
        closedFlag = true
        writerCond.signalAll(); readerCond.signalAll()
        try { remote?.close() } catch (_: Exception) { }
        onClosed(this)
    }

    private fun touch() { lastActiveNanos = env.nanos() }

    private companion object {
        const val DEFAULT_MSS = 1360
        const val UP_CAP = 64 * 1024
        const val DOWN_CAP = 64 * 1024
        const val CWND = 48 * 1024
        const val RTO_INITIAL_NANOS = 400_000_000L
        const val RTO_MAX_NANOS = 4_000_000_000L
        const val MAX_PUMP_WAIT_NANOS = 50_000_000L
    }
}
