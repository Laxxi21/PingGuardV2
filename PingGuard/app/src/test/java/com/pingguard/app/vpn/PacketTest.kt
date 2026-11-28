package com.pingguard.app.vpn

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketTest {
    private val a = byteArrayOf(10, 0, 0, 2)
    private val b = byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)

    private fun pseudoValid(p: ByteArray, proto: Int): Boolean {
        val len = p.size - 20
        var sum = (u16(p, 12) + u16(p, 14) + u16(p, 16) + u16(p, 18) + proto + len).toLong()
        return checksum(p, 20, len, sum) == 0
    }

    @Test fun tcpRoundTripWithMssAndValidChecksums() {
        val data = "halo dunia".toByteArray()
        val p = PacketBuilder.tcp(a, b, 40000, 443, 0xFFFFFFF0L, 123, F_SYN or F_ACK, 65535, data, 0, data.size, mss = 1360)
        assertEquals(0, checksum(p, 0, 20))
        assertTrue(pseudoValid(p, PROTO_TCP))
        val ip = parseIp4(p, p.size)!!
        assertEquals(PROTO_TCP, ip.protocol)
        assertArrayEquals(a, ip.src); assertArrayEquals(b, ip.dst)
        val t = parseTcp(ip)!!
        assertEquals(40000, t.srcPort); assertEquals(443, t.dstPort)
        assertEquals(0xFFFFFFF0L, t.seq); assertEquals(123L, t.ack)
        assertTrue(t.has(F_SYN) && t.has(F_ACK))
        assertEquals(1360, t.mss)
        assertEquals("halo dunia", String(p, t.payloadOff, t.payloadLen))
    }

    @Test fun udpRoundTripAndChecksum() {
        val data = ByteArray(33) { it.toByte() }
        val p = PacketBuilder.udp(a, b, 5000, 53, data, 0, data.size)
        assertTrue(pseudoValid(p, PROTO_UDP))
        val u = parseUdp(parseIp4(p, p.size)!!)!!
        assertEquals(5000, u.srcPort); assertEquals(53, u.dstPort); assertEquals(33, u.payloadLen)
        assertArrayEquals(data, p.copyOfRange(u.payloadOff, u.payloadOff + u.payloadLen))
    }

    @Test fun rejectsMalformedAndFragmentedPackets() {
        val p = PacketBuilder.udp(a, b, 1, 2, ByteArray(4), 0, 4)
        assertNull(parseIp4(p, 10))
        assertNull(parseIp4(p, p.size - 1)) // total length > len
        val frag = p.copyOf(); put16(frag, 6, 0x2000) // MF
        assertNull(parseIp4(frag, frag.size))
        val v6 = p.copyOf(); v6[0] = 0x60
        assertNull(parseIp4(v6, v6.size))
        assertNotNull(parseIp4(p, p.size))
    }

    @Test fun sequenceArithmeticWrapsAround() {
        assertEquals(5L, seqAdd(0xFFFFFFFBL, 10))
        assertEquals(10, seqDiff(5L, 0xFFFFFFFBL))
        assertEquals(-10, seqDiff(0xFFFFFFFBL, 5L))
    }

    @Test fun ringBufferWrapsAround() {
        val r = ByteRing(8)
        assertEquals(6, r.put(ByteArray(6) { it.toByte() }, 0, 6))
        r.drop(5)
        assertEquals(7, r.put(byteArrayOf(10, 11, 12, 13, 14, 15, 16, 17), 0, 8)) // sisa ruang 7
        val out = ByteArray(8); r.peek(0, out, 0, 8)
        assertArrayEquals(byteArrayOf(5, 10, 11, 12, 13, 14, 15, 16), out)
        assertEquals(8, r.size)
    }
}
