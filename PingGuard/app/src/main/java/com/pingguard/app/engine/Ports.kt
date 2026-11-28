package com.pingguard.app.engine

import com.pingguard.app.domain.BoostStatus
import com.pingguard.app.domain.NetworkInfo
import com.pingguard.app.domain.ProbeTarget
import com.pingguard.app.domain.RateLimits
import kotlinx.coroutines.flow.Flow

/** Sumber daftar jaringan aktif (Wi-Fi/seluler) beserta info sinyalnya. */
interface NetworkSource {
    fun observe(): Flow<List<NetworkInfo>>
    /** Info terbaru satu jaringan (RSSI segar); null bila jaringan sudah hilang. */
    fun infoOf(id: Long): NetworkInfo?
}

/** Mengukur RTT lewat jaringan tertentu. Mengembalikan null bila timeout/gagal. */
interface Prober {
    suspend fun probe(networkId: Long, target: ProbeTarget, timeoutMs: Int): Long?
}

interface ThroughputReader {
    /** Throughput seluruh perangkat sejak panggilan sebelumnya (Mbps); null bila belum bisa dihitung. */
    fun sampleMbps(): Double?
}

/** Menahan mode Wi-Fi latensi rendah selama stabilisasi aktif. */
interface Boost {
    fun apply(active: Boolean, wifiPresent: Boolean): BoostStatus
    fun release()
}

/** Laju trafik latar yang benar-benar lewat pembatas (bps, dihaluskan). */
data class TrafficRates(val upBps: Long, val downBps: Long)

/** Pembatas trafik latar (VPN lokal). Game dikecualikan dari terowongan, jadi tidak ikut dibatasi. */
interface TrafficShaper {
    /** true bila terowongan sedang aktif dan menerima batas. */
    val active: Boolean
    fun apply(limits: RateLimits)
    fun rates(): TrafficRates
}

/** Pengganti saat pembatas tidak tersedia/dimatikan. */
object NoShaper : TrafficShaper {
    override val active: Boolean = false
    override fun apply(limits: RateLimits) {}
    override fun rates(): TrafficRates = TrafficRates(0, 0)
}
