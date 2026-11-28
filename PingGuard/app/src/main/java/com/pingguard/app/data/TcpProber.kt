package com.pingguard.app.data

import android.os.SystemClock
import com.pingguard.app.domain.ProbeTarget
import com.pingguard.app.engine.Prober
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress

/**
 * RTT = waktu TCP handshake ke alamat IP literal (tanpa DNS), lewat soket yang terikat ke
 * jaringan tertentu sehingga Wi-Fi dan seluler bisa diukur bersamaan.
 */
class TcpProber(private val source: AndroidNetworkSource) : Prober {
    override suspend fun probe(networkId: Long, target: ProbeTarget, timeoutMs: Int): Long? =
        withContext(Dispatchers.IO) {
            val network = source.network(networkId) ?: return@withContext null
            val socket = try {
                network.socketFactory.createSocket()
            } catch (_: IOException) {
                return@withContext null
            }
            val start = SystemClock.elapsedRealtimeNanos()
            try {
                socket.connect(InetSocketAddress(target.host, target.port), timeoutMs)
                ((SystemClock.elapsedRealtimeNanos() - start) / 1_000_000L).coerceAtLeast(1L)
            } catch (_: IOException) {
                null
            } finally {
                try { socket.close() } catch (_: IOException) { }
            }
        }
}
