package com.pingguard.app.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.ParcelFileDescriptor
import com.pingguard.app.PingGuardApp
import com.pingguard.app.vpn.DefaultFlowEnv
import com.pingguard.app.vpn.RemoteConnector
import com.pingguard.app.vpn.RemoteTcp
import com.pingguard.app.vpn.RemoteUdp
import com.pingguard.app.vpn.ShapingCore
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * VPN lokal (tanpa server): semua aplikasi KECUALI PingGuard dan game terpilih dialirkan lewat
 * [ShapingCore], yang meneruskan ke internet lewat soket yang dilindungi ([protect]) sambil
 * membatasi lajunya. Game dikecualikan dari terowongan, jadi paketnya tidak tersentuh sama sekali.
 */
class PingGuardVpnService : VpnService() {
    private var tun: ParcelFileDescriptor? = null
    private var core: ShapingCore? = null
    private var env: DefaultFlowEnv? = null
    private var reader: Thread? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { teardown(); stopSelf(); return START_NOT_STICKY }
            ACTION_RESTART -> teardown()
        }
        if (core == null && !establish()) { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onRevoke() { teardown(); stopSelf() }

    override fun onDestroy() { teardown(); super.onDestroy() }

    private fun establish(): Boolean {
        val app = application as PingGuardApp
        val builder = Builder()
            .setSession("PingGuard")
            .addAddress(TUN_ADDRESS, 32)
            .addRoute("0.0.0.0", 0)
            .setMtu(MTU)
            .setBlocking(true)
            .setMetered(false)
        // PingGuard sendiri dikecualikan: probe latensinya harus lewat jalur fisik yang sama dengan antrean.
        excludeApp(builder, packageName)
        app.shapingSettings.games.forEach { excludeApp(builder, it) }

        val pfd: ParcelFileDescriptor = try {
            builder.establish()
        } catch (e: Exception) {
            null
        } ?: return false // izin VPN dicabut/belum diberikan
        tun = pfd

        val output = FileOutputStream(pfd.fileDescriptor)
        val input = FileInputStream(pfd.fileDescriptor)
        val flowEnv = DefaultFlowEnv().also { env = it }
        val c = ShapingCore(
            sink = { packet -> synchronized(output) { try { output.write(packet) } catch (_: IOException) { } } },
            connector = ProtectedConnector(this),
            env = flowEnv,
        )
        core = c
        app.vpnShaper.attach(c)
        reader = Thread({
            val buf = ByteArray(MTU + 64)
            while (!Thread.currentThread().isInterrupted) {
                val n = try { input.read(buf) } catch (e: IOException) { break }
                if (n < 0) break
                if (n > 0) c.onPacket(buf, n)
            }
        }, "pg-tun-reader").apply { isDaemon = true; start() }
        return true
    }

    private fun excludeApp(builder: Builder, pkg: String) {
        try { builder.addDisallowedApplication(pkg) } catch (_: PackageManager.NameNotFoundException) { }
    }

    private fun teardown() {
        (application as? PingGuardApp)?.vpnShaper?.detach()
        reader?.interrupt(); reader = null
        core?.close(); core = null
        env?.shutdown(); env = null
        try { tun?.close() } catch (_: IOException) { }
        tun = null
    }

    companion object {
        private const val TUN_ADDRESS = "10.77.0.2"
        private const val MTU = 1500
        private const val ACTION_STOP = "com.pingguard.app.VPN_STOP"
        private const val ACTION_RESTART = "com.pingguard.app.VPN_RESTART"

        /** Intent persetujuan VPN sistem; null bila izin sudah diberikan. */
        fun consentIntent(context: Context): Intent? = VpnService.prepare(context)

        fun start(context: Context) {
            context.startService(Intent(context, PingGuardVpnService::class.java))
        }

        /** Bangun ulang terowongan, mis. setelah daftar game berubah. */
        fun restart(context: Context) {
            context.startService(Intent(context, PingGuardVpnService::class.java).setAction(ACTION_RESTART))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, PingGuardVpnService::class.java).setAction(ACTION_STOP))
        }
    }
}

/** Membuka soket nyata yang dikecualikan dari terowongan lewat [VpnService.protect]. */
private class ProtectedConnector(private val vpn: VpnService) : RemoteConnector {
    override fun connectTcp(ip: ByteArray, port: Int): RemoteTcp {
        val s = Socket()
        try {
            if (!vpn.protect(s)) throw IOException("protect gagal")
            s.tcpNoDelay = true
            s.receiveBufferSize = RCV_BUF // kecil: antrean di jalur nyata tetap pendek
            s.connect(InetSocketAddress(InetAddress.getByAddress(ip), port), CONNECT_TIMEOUT_MS)
        } catch (e: IOException) {
            try { s.close() } catch (_: IOException) { }
            throw e
        }
        return SocketTcp(s)
    }

    override fun openUdp(ip: ByteArray, port: Int): RemoteUdp {
        val d = DatagramSocket()
        try {
            if (!vpn.protect(d)) throw IOException("protect gagal")
            d.connect(InetSocketAddress(InetAddress.getByAddress(ip), port))
        } catch (e: IOException) {
            d.close()
            throw e
        }
        return DatagramUdp(d)
    }

    private companion object {
        const val RCV_BUF = 64 * 1024
        const val CONNECT_TIMEOUT_MS = 8_000
    }
}

private class SocketTcp(private val s: Socket) : RemoteTcp {
    private val input = s.getInputStream()
    private val output = s.getOutputStream()
    override fun read(buf: ByteArray, off: Int, len: Int): Int = input.read(buf, off, len)
    override fun write(buf: ByteArray, off: Int, len: Int) { output.write(buf, off, len); output.flush() }
    override fun shutdownOutput() { try { s.shutdownOutput() } catch (_: IOException) { } }
    override fun close() { try { s.close() } catch (_: IOException) { } }
}

private class DatagramUdp(private val d: DatagramSocket) : RemoteUdp {
    override fun send(buf: ByteArray, off: Int, len: Int) { d.send(DatagramPacket(buf, off, len)) }
    override fun receive(buf: ByteArray): Int {
        val p = DatagramPacket(buf, buf.size)
        return try { d.receive(p); p.length } catch (e: IOException) { -1 }
    }
    override fun close() { d.close() }
}
