package com.pingguard.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.pingguard.app.MainActivity
import com.pingguard.app.PingGuardApp
import com.pingguard.app.R
import com.pingguard.app.domain.Advice
import com.pingguard.app.domain.MonitorState
import com.pingguard.app.domain.Stage
import com.pingguard.app.ui.AdviceText
import com.pingguard.app.ui.stageLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Foreground service: menjaga pemantauan tetap hidup saat game di depan layar. */
class MonitorService : Service() {
    private var scope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = (application as PingGuardApp).engine
        if (intent?.action == ACTION_STOP) {
            scope?.cancel(); scope = null
            engine.stop()
            PingGuardVpnService.stop(this)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (scope != null) return START_STICKY
        createChannels()
        ServiceCompat.startForeground(
            this, ONGOING_ID, ongoing("Memulai pemantauan…"),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scope = it }
        engine.start()
        // Terowongan hanya berguna selama pemantauan jalan (pengatur laju ada di engine).
        if ((application as PingGuardApp).shapingSettings.enabled && PingGuardVpnService.consentIntent(this) == null) {
            PingGuardVpnService.start(this)
        }
        s.launch {
            engine.state.map(::summary).distinctUntilChanged().collect { text ->
                getSystemService(NotificationManager::class.java).notify(ONGOING_ID, ongoing(text))
            }
        }
        s.launch { engine.alerts.collect(::notifyAlert) }
        return START_STICKY
    }

    override fun onDestroy() {
        scope?.cancel(); scope = null
        (application as PingGuardApp).engine.stop()
        PingGuardVpnService.stop(this)
        super.onDestroy()
    }

    private fun summary(state: MonitorState): String {
        val worst = state.reports.maxByOrNull { it.smart.stage.ordinal }
        val ms = state.reports.firstNotNullOfOrNull { it.smart.stableMs }
        return buildString {
            append(if (ms != null) "$ms ms stabil" else "Mengukur…")
            if (worst != null) append(" · ").append(stageLabel(worst.smart.stage))
        }
    }

    private fun ongoing(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, MonitorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CH_ONGOING)
            .setSmallIcon(R.drawable.ic_stat_ping)
            .setContentTitle("PingGuard aktif")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Hentikan", stop)
            .build()
    }

    /** Satu ketukan membuka panel jaringan sistem, tempat pengguna bisa pindah Wi-Fi/seluler. */
    private fun notifyAlert(advice: Advice) {
        val panel = PendingIntent.getActivity(
            this, 2, Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, CH_ALERT)
            .setSmallIcon(R.drawable.ic_stat_ping)
            .setContentTitle("Koneksi tidak stabil")
            .setContentText(AdviceText.of(advice))
            .setStyle(NotificationCompat.BigTextStyle().bigText(AdviceText.of(advice)))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(panel)
            .addAction(0, "Buka panel jaringan", panel)
            .build()
        getSystemService(NotificationManager::class.java).notify(ALERT_ID, n)
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_ONGOING, "Pemantauan", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALERT, "Peringatan jaringan", NotificationManager.IMPORTANCE_HIGH))
    }

    companion object {
        private const val CH_ONGOING = "pingguard_ongoing"
        private const val CH_ALERT = "pingguard_alert"
        private const val ONGOING_ID = 1
        private const val ALERT_ID = 2
        private const val ACTION_STOP = "com.pingguard.app.STOP"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, MonitorService::class.java))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MonitorService::class.java).setAction(ACTION_STOP))
        }
    }
}
