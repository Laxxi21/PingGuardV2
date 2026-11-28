package com.pingguard.app.data

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.pingguard.app.domain.BoostStatus
import com.pingguard.app.engine.Boost

/**
 * Menahan WifiLock mode latensi rendah (API 29+) agar radio Wi-Fi tidak masuk power-save, yang
 * menjadi sumber lonjakan ping periodik. Catatan platform: Android hanya menghormati mode ini saat
 * layar menyala dan aplikasi terlihat di depan; di luar itu kunci ditahan tapi tidak berpengaruh.
 */
class WifiLowLatencyBoost(context: Context) : Boost {
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
    private var lock: WifiManager.WifiLock? = null

    @Synchronized
    override fun apply(active: Boolean, wifiPresent: Boolean): BoostStatus {
        if (!active) {
            release()
            return BoostStatus.OFF
        }
        if (!wifiPresent) return BoostStatus.WAITING_FOR_WIFI
        if (wifi == null) return BoostStatus.UNSUPPORTED
        if (Build.VERSION.SDK_INT >= 30 && !wifi.isLowLatencyModeSupported) return BoostStatus.UNSUPPORTED
        return try {
            val l = lock ?: wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PingGuard:lowlatency")
                .also { it.setReferenceCounted(false); lock = it }
            if (!l.isHeld) l.acquire()
            BoostStatus.HELD
        } catch (_: SecurityException) {
            BoostStatus.UNSUPPORTED
        }
    }

    @Synchronized
    override fun release() {
        lock?.takeIf { it.isHeld }?.release()
    }
}
