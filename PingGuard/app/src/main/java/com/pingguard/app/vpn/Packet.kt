package com.pingguard.app.vpn

import java.util.concurrent.atomic.AtomicInteger

internal const val PROTO_TCP = 6
internal const val PROTO_UDP = 17
internal const val F_FIN = 0x01
internal const val F_SYN = 0x02
internal const val F_RST = 0x04
internal const val F_PSH = 0x08
internal const val F_ACK = 0x10
internal const val SEQ_MASK = 0xFFFFFFFFL

internal fun seqAdd(a: Long, n: Int): Long = (a + n) and SEQ_MASK
/** Selisih bertanda a - b pada ruang 32-bit. */
internal fun seqDiff(a: Long, b: Long): Int = (a - b).toInt()

internal fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
internal fun u16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
internal fun u32(b: ByteArray, i: Int): Long =
    (u16(b, i).toLong() shl 16) or u16(b, i + 2).toLong()

internal fun put16(b: ByteArray, i: Int, v: Int) { b[i] = (v shr 8).toByte(); b[i + 1] = v.toByte() }
internal fun put32(b: ByteArray, i: Int, v: Long) { put16(b, i, (v shr 16).toInt() and 0xFFFF); put16(b, i + 2, v.toInt() and 0xFFFF) }

/** Checksum komplemen-satu 16-bit (RFC 1071) atas [len] byte, dengan jumlah awal [initial]. */
internal fun checksum(b: ByteArray, off: Int, len: Int, initial: Long = 0): Int {
    var sum = initial
    var i = off
    val end = off + len
    while (i + 1 < end) { sum += u16(b, i); i += 2 }
    if (i < end) sum += u8(b, i) shl 8
    while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
    return sum.inv().toInt() and 0xFFFF
}

private fun pseudoSum(src: ByteArray, dst: ByteArray, proto: Int, len: Int): Long =
    u16(src, 0).toLong() + u16(src, 2) + u16(dst, 0) + u16(dst, 2) + proto + len

internal class Ip4(val buf: ByteArray, val len: Int, val protocol: Int, val src: ByteArray, val dst: ByteArray,
                   val payloadOff: Int, val payloadLen: Int)

/** Mengurai header IPv4; null untuk paket rusak, non-IPv4, atau terfragmentasi. */
internal fun parseIp4(buf: ByteArray, len: Int): Ip4? {
    if (len < 20 || (u8(buf, 0) shr 4) != 4) return null
    val ihl = (u8(buf, 0) and 0x0F) * 4
    val total = u16(buf, 2)
    if (ihl < 20 || total < ihl || total > len) return null
    if (u16(buf, 6) and 0x3FFF != 0) return null // MF atau offset fragmen
    return Ip4(buf, total, u8(buf, 9), buf.copyOfRange(12, 16), buf.copyOfRange(16, 20), ihl, total - ihl)
}

internal class Tcp(
    val srcPort: Int, val dstPort: Int, val seq: Long, val ack: Long, val flags: Int, val window: Int,
    val payloadOff: Int, val payloadLen: Int, val mss: Int?, val buf: ByteArray,
) {
    fun has(f: Int) = flags and f != 0
}

internal fun parseTcp(ip: Ip4): Tcp? {
    val b = ip.buf; val o = ip.payloadOff
    if (ip.payloadLen < 20) return null
    val dataOff = (u8(b, o + 12) shr 4) * 4
    if (dataOff < 20 || dataOff > ip.payloadLen) return null
    var mss: Int? = null
    var i = o + 20
    val optEnd = o + dataOff
    while (i < optEnd) {
        val kind = u8(b, i)
        if (kind == 0) break
        if (kind == 1) { i++; continue }
        if (i + 1 >= optEnd) break
        val l = u8(b, i + 1)
        if (l < 2 || i + l > optEnd) break
        if (kind == 2 && l == 4) mss = u16(b, i + 2)
        i += l
    }
    return Tcp(
        u16(b, o), u16(b, o + 2), u32(b, o + 4), u32(b, o + 8), u8(b, o + 13), u16(b, o + 14),
        o + dataOff, ip.payloadLen - dataOff, mss, b,
    )
}

internal class Udp(val srcPort: Int, val dstPort: Int, val payloadOff: Int, val payloadLen: Int, val buf: ByteArray)

internal fun parseUdp(ip: Ip4): Udp? {
    if (ip.payloadLen < 8) return null
    val b = ip.buf; val o = ip.payloadOff
    val l = u16(b, o + 4)
    if (l < 8 || l > ip.payloadLen) return null
    return Udp(u16(b, o), u16(b, o + 2), o + 8, l - 8, b)
}

internal object PacketBuilder {
    private val ids = AtomicInteger(1)

    private fun ipHeader(b: ByteArray, total: Int, proto: Int, src: ByteArray, dst: ByteArray) {
        b[0] = 0x45; b[1] = 0
        put16(b, 2, total)
        put16(b, 4, ids.getAndIncrement() and 0xFFFF)
        put16(b, 6, 0x4000) // DF
        b[8] = 64; b[9] = proto.toByte()
        put16(b, 10, 0)
        System.arraycopy(src, 0, b, 12, 4); System.arraycopy(dst, 0, b, 16, 4)
        put16(b, 10, checksum(b, 0, 20))
    }

    fun tcp(
        src: ByteArray, dst: ByteArray, sport: Int, dport: Int, seq: Long, ack: Long, flags: Int, window: Int,
        payload: ByteArray? = null, off: Int = 0, len: Int = 0, mss: Int? = null,
    ): ByteArray {
        val optLen = if (mss != null) 4 else 0
        val tcpLen = 20 + optLen + len
        val b = ByteArray(20 + tcpLen)
        ipHeader(b, b.size, PROTO_TCP, src, dst)
        val o = 20
        put16(b, o, sport); put16(b, o + 2, dport)
        put32(b, o + 4, seq); put32(b, o + 8, ack)
        b[o + 12] = (((20 + optLen) / 4) shl 4).toByte()
        b[o + 13] = flags.toByte()
        put16(b, o + 14, window.coerceIn(0, 65535))
        if (mss != null) { b[o + 20] = 2; b[o + 21] = 4; put16(b, o + 22, mss) }
        if (payload != null && len > 0) System.arraycopy(payload, off, b, o + 20 + optLen, len)
        put16(b, o + 16, checksum(b, o, tcpLen, pseudoSum(src, dst, PROTO_TCP, tcpLen)))
        return b
    }

    fun udp(src: ByteArray, dst: ByteArray, sport: Int, dport: Int, payload: ByteArray, off: Int, len: Int): ByteArray {
        val udpLen = 8 + len
        val b = ByteArray(20 + udpLen)
        ipHeader(b, b.size, PROTO_UDP, src, dst)
        val o = 20
        put16(b, o, sport); put16(b, o + 2, dport); put16(b, o + 4, udpLen)
        System.arraycopy(payload, off, b, o + 8, len)
        var c = checksum(b, o, udpLen, pseudoSum(src, dst, PROTO_UDP, udpLen))
        if (c == 0) c = 0xFFFF
        put16(b, o + 6, c)
        return b
    }
}
