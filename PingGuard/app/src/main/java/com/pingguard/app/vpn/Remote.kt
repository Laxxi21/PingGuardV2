package com.pingguard.app.vpn

import java.io.IOException

/** Soket TCP nyata ke server (di Android: dilindungi dari terowongan lewat VpnService.protect). */
interface RemoteTcp {
    /** Blok sampai ada data; -1 = server menutup. */
    @Throws(IOException::class) fun read(buf: ByteArray, off: Int, len: Int): Int
    @Throws(IOException::class) fun write(buf: ByteArray, off: Int, len: Int)
    fun shutdownOutput()
    fun close()
}

interface RemoteUdp {
    @Throws(IOException::class) fun send(buf: ByteArray, off: Int, len: Int)
    /** Blok sampai ada datagram; -1 = ditutup. */
    @Throws(IOException::class) fun receive(buf: ByteArray): Int
    fun close()
}

interface RemoteConnector {
    @Throws(IOException::class) fun connectTcp(ip: ByteArray, port: Int): RemoteTcp
    @Throws(IOException::class) fun openUdp(ip: ByteArray, port: Int): RemoteUdp
}

/** Tujuan paket IP mentah yang dikembalikan ke aplikasi (di Android: tulis ke TUN). */
fun interface PacketSink {
    fun write(packet: ByteArray)
}

/** Eksekusi latar + penjadwalan; dipisah agar mudah diuji. */
interface FlowEnv {
    fun execute(task: Runnable)
    fun schedule(delayNanos: Long, task: Runnable)
    fun nanos(): Long
}
