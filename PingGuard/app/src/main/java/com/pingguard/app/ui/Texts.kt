package com.pingguard.app.ui

import com.pingguard.app.domain.Advice
import com.pingguard.app.domain.BoostStatus
import com.pingguard.app.domain.Posture
import com.pingguard.app.domain.SignalState
import com.pingguard.app.domain.Stage
import com.pingguard.app.domain.Trend

object AdviceText {
    fun of(a: Advice): String = when (a) {
        Advice.WIFI_WEAK_SIGNAL -> "Sinyal Wi-Fi lemah. Dekati router atau pindah ke seluler lewat panel jaringan."
        Advice.SIGNAL_DEGRADING -> "Sinyal Wi-Fi sedang menurun. Tetap di posisi ini atau mendekat ke router."
        Advice.WIFI_PREFER_5GHZ -> "Anda di Wi-Fi 2,4 GHz yang ramai. Pindah ke 5 GHz bila tersedia."
        Advice.CELLULAR_BETTER -> "Seluler terukur jauh lebih stabil daripada Wi-Fi. Pertimbangkan pindah ke seluler."
        Advice.WIFI_BETTER -> "Wi-Fi terukur jauh lebih stabil daripada seluler."
        Advice.BACKGROUND_TRAFFIC -> "Ada trafik besar di latar (unduhan/pembaruan) yang menaikkan ping. Jeda unduhan tersebut."
        Advice.ALL_UNSTABLE -> "Semua jaringan sedang tidak stabil. Kemungkinan gangguan di sisi operator/server."
    }
}

fun stageLabel(s: Stage): String = when (s) {
    Stage.STEADY -> "Normal"
    Stage.WATCH -> "Waspada"
    Stage.PROTECT -> "Proteksi"
    Stage.RECOVERING -> "Pemulihan"
}

fun signalLabel(s: SignalState): String = when (s) {
    SignalState.UNKNOWN -> "—"
    SignalState.GOOD -> "Baik"
    SignalState.DEGRADING -> "Menurun"
    SignalState.WEAK -> "Lemah"
    SignalState.RECOVERING -> "Pulih"
}

fun trendLabel(t: Trend): String = when (t) {
    Trend.RISING -> "↑ naik"
    Trend.STEADY -> "→ stabil"
    Trend.FALLING -> "↓ turun"
}

fun boostLabel(b: BoostStatus): String = when (b) {
    BoostStatus.OFF -> "Mode Wi-Fi latensi rendah: siaga"
    BoostStatus.WAITING_FOR_WIFI -> "Menunggu Wi-Fi untuk mode latensi rendah"
    BoostStatus.HELD -> "Mode Wi-Fi latensi rendah: aktif"
    BoostStatus.UNSUPPORTED -> "Perangkat tidak mendukung mode Wi-Fi latensi rendah"
}

fun postureLabel(p: Posture): String = when (p) {
    Posture.OFF -> "Mati"
    Posture.NORMAL -> "Normal"
    Posture.WEAK_SIGNAL -> "Sinyal lemah: batas diketatkan demi ping stabil"
}

/** 1_500_000 -> "1,5 Mbps"; 320_000 -> "320 kbps". */
fun formatBps(bps: Long): String = when {
    bps >= 1_000_000 -> "%.1f Mbps".format(bps / 1_000_000.0)
    else -> "%d kbps".format(bps / 1_000)
}

fun limitLabel(limitBps: Long?): String = limitBps?.let(::formatBps) ?: "bebas"
