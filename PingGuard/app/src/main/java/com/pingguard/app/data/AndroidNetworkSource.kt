package com.pingguard.app.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import com.pingguard.app.domain.NetworkInfo
import com.pingguard.app.domain.Transport
import com.pingguard.app.domain.WifiBand
import com.pingguard.app.engine.NetworkSource
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.ConcurrentHashMap

class AndroidNetworkSource(context: Context) : NetworkSource {
    private val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val networks = ConcurrentHashMap<Long, Network>()

    fun network(id: Long): Network? = networks[id]

    override fun observe(): Flow<List<NetworkInfo>> = callbackFlow {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networks[network.networkHandle] = network
                trySend(snapshot())
            }

            override fun onLost(network: Network) {
                networks.remove(network.networkHandle)
                trySend(snapshot())
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(snapshot())
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .build()
        cm.registerNetworkCallback(request, callback)
        trySend(snapshot())
        awaitClose { cm.unregisterNetworkCallback(callback) }
    }

    override fun infoOf(id: Long): NetworkInfo? = networks[id]?.let { describe(it) }

    private fun snapshot(): List<NetworkInfo> = networks.values.mapNotNull { describe(it) }

    private fun describe(network: Network): NetworkInfo? {
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val id = network.networkHandle
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                val wifi = caps.transportInfo as? WifiInfo
                NetworkInfo(
                    id = id,
                    transport = Transport.WIFI,
                    rssiDbm = wifi?.rssi?.takeIf { it > -127 && it < 0 },
                    wifiBand = wifi?.frequency?.let(::bandOf),
                    linkSpeedMbps = wifi?.linkSpeed?.takeIf { it > 0 },
                )
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                NetworkInfo(id = id, transport = Transport.CELLULAR, rssiDbm = null)
            else -> null
        }
    }

    private fun bandOf(mhz: Int): WifiBand? = when {
        mhz in 2400..2500 -> WifiBand.GHZ_2_4
        mhz in 4900..5900 -> WifiBand.GHZ_5
        mhz >= 5925 -> WifiBand.GHZ_6
        else -> null
    }
}
