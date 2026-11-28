package com.pingguard.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.pingguard.app.domain.MonitorState
import com.pingguard.app.domain.NetworkReport
import com.pingguard.app.domain.Posture
import com.pingguard.app.domain.ShapingStatus
import com.pingguard.app.domain.Stage
import com.pingguard.app.domain.Transport
import com.pingguard.app.service.MonitorService
import com.pingguard.app.service.PingGuardVpnService
import com.pingguard.app.ui.AdviceText
import com.pingguard.app.ui.boostLabel
import com.pingguard.app.ui.formatBps
import com.pingguard.app.ui.limitLabel
import com.pingguard.app.ui.postureLabel
import com.pingguard.app.ui.signalLabel
import com.pingguard.app.ui.stageLabel
import com.pingguard.app.ui.trendLabel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as PingGuardApp
        val engine = app.engine
        val settings = app.shapingSettings
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    val state by engine.state.collectAsState()
                    var shapingOn by remember { mutableStateOf(settings.enabled) }
                    var games by remember { mutableStateOf(settings.games) }
                    var picking by remember { mutableStateOf(false) }

                    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
                        MonitorService.start(this@MainActivity)
                    }
                    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                        if (result.resultCode == Activity.RESULT_OK) {
                            settings.enabled = true
                            shapingOn = true
                            if (engine.state.value.running) PingGuardVpnService.start(this@MainActivity)
                        }
                    }

                    Screen(
                        state = state,
                        shapingOn = shapingOn,
                        gameCount = games.size,
                        onToggle = {
                            if (state.running) MonitorService.stop(this@MainActivity)
                            else if (Build.VERSION.SDK_INT >= 33) notif.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else MonitorService.start(this@MainActivity)
                        },
                        onShapingChange = { on ->
                            if (on) {
                                val ask = PingGuardVpnService.consentIntent(this@MainActivity)
                                if (ask != null) {
                                    consent.launch(ask) // izin VPN sistem; hasilnya diterima di atas
                                } else {
                                    settings.enabled = true
                                    shapingOn = true
                                    if (state.running) PingGuardVpnService.start(this@MainActivity)
                                }
                            } else {
                                settings.enabled = false
                                shapingOn = false
                                PingGuardVpnService.stop(this@MainActivity)
                            }
                        },
                        onPickGames = { picking = true },
                    )

                    if (picking) {
                        val apps = remember { launchableApps(this@MainActivity) }
                        GamePickerDialog(
                            apps = apps,
                            selected = games,
                            onSave = { chosen ->
                                settings.games = chosen
                                games = chosen
                                picking = false
                                // Daftar pengecualian hanya berlaku saat terowongan dibangun.
                                if (shapingOn && state.running) PingGuardVpnService.restart(this@MainActivity)
                            },
                            onCancel = { picking = false },
                        )
                    }
                }
            }
        }
    }
}

private data class AppEntry(val pkg: String, val label: String)

/** Aplikasi yang punya ikon peluncur (kandidat game), tanpa PingGuard sendiri. */
private fun launchableApps(context: Context): List<AppEntry> {
    val pm = context.packageManager
    val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return pm.queryIntentActivities(query, 0)
        .map { AppEntry(it.activityInfo.packageName, it.loadLabel(pm).toString()) }
        .filter { it.pkg != context.packageName }
        .distinctBy { it.pkg }
        .sortedBy { it.label.lowercase() }
}

@Composable
private fun Screen(
    state: MonitorState,
    shapingOn: Boolean,
    gameCount: Int,
    onToggle: () -> Unit,
    onShapingChange: (Boolean) -> Unit,
    onPickGames: () -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Button(onClick = onToggle, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.running) "Hentikan pemantauan" else "Mulai pemantauan")
            }
        }
        item { ShapingCard(state.shaping, state.running, shapingOn, gameCount, onShapingChange, onPickGames) }
        if (state.running) {
            item { Text(boostLabel(state.boost), style = MaterialTheme.typography.labelLarge) }
            state.throughputMbps?.let { item { Text("Trafik perangkat: %.1f Mbps".format(it)) } }
            items(state.reports, key = { it.info.id }) { NetworkCard(it) }
            if (state.advice.isNotEmpty()) {
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Saran", style = MaterialTheme.typography.titleMedium)
                            state.advice.forEach { Text("• " + AdviceText.of(it)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ShapingCard(
    s: ShapingStatus,
    running: Boolean,
    on: Boolean,
    gameCount: Int,
    onChange: (Boolean) -> Unit,
    onPickGames: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Batasi trafik latar", style = MaterialTheme.typography.titleMedium)
                Switch(checked = on, onCheckedChange = onChange)
            }
            Text(
                "VPN lokal (tanpa server): unduhan/unggahan aplikasi lain diperlambat otomatis saat ping naik. " +
                    "Game yang dipilih tidak lewat VPN, jadi tidak ikut dibatasi.",
                style = MaterialTheme.typography.bodySmall,
            )
            TextButton(onClick = onPickGames) { Text("Game dikecualikan: $gameCount (ubah)") }
            if (on && running) {
                if (s.posture == Posture.OFF) {
                    Text("Menunggu terowongan VPN aktif…")
                } else {
                    Text("Status: ${postureLabel(s.posture)}")
                    Text("Batas unduh ${limitLabel(s.limits.downBps)} · unggah ${limitLabel(s.limits.upBps)}")
                    Text("Trafik latar kini: ↓ ${formatBps(s.downBps)} · ↑ ${formatBps(s.upBps)}")
                }
            }
        }
    }
}

@Composable
private fun GamePickerDialog(
    apps: List<AppEntry>,
    selected: Set<String>,
    onSave: (Set<String>) -> Unit,
    onCancel: () -> Unit,
) {
    var chosen by remember { mutableStateOf(selected) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Game yang tidak dibatasi") },
        text = {
            LazyColumn(Modifier.height(360.dp)) {
                items(apps, key = { it.pkg }) { app ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clickable { chosen = if (app.pkg in chosen) chosen - app.pkg else chosen + app.pkg }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = app.pkg in chosen, onCheckedChange = null)
                        Text(app.label, Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(chosen) }) { Text("Simpan") } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Batal") } },
    )
}

@Composable
private fun NetworkCard(r: NetworkReport) {
    val s = r.smart
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (r.info.transport == Transport.WIFI) "Wi-Fi" else "Seluler", style = MaterialTheme.typography.titleMedium)
                Text(stageLabel(s.stage), color = stageColor(s.stage))
            }
            Text(
                s.stableMs?.let { "$it ms" } ?: "Mengukur…",
                style = MaterialTheme.typography.headlineLarge,
            )
            Text("Mentah: ${r.lastRttMs?.let { "$it ms" } ?: "timeout"} · ${trendLabel(s.trend)} · risiko lonjakan ${s.spikeRisk}%")
            Text("Jitter ${r.stats.jitterMs ?: "—"} ms · loss ${r.stats.lossPercent}%")
            if (r.info.transport == Transport.WIFI) {
                Text("Sinyal ${signalLabel(s.signal)}" + (r.info.rssiDbm?.let { " ($it dBm)" } ?: ""))
            }
            if (s.stage == Stage.RECOVERING) {
                LinearProgressIndicator(progress = { s.recoveryPercent / 100f }, modifier = Modifier.fillMaxWidth())
                Text("Pemulihan bertahap ${s.recoveryPercent}%")
            }
            Sparkline(r.history, Modifier.fillMaxWidth().height(56.dp))
        }
    }
}

private fun stageColor(s: Stage): Color = when (s) {
    Stage.STEADY -> Color(0xFF2E7D32)
    Stage.WATCH -> Color(0xFFF9A825)
    Stage.PROTECT -> Color(0xFFC62828)
    Stage.RECOVERING -> Color(0xFF1565C0)
}

@Composable
private fun Sparkline(history: List<Long?>, modifier: Modifier) {
    val line = MaterialTheme.colorScheme.primary
    val lossColor = Color(0xFFC62828)
    Canvas(modifier) {
        val values = history.filterNotNull()
        if (history.size < 2 || values.isEmpty()) return@Canvas
        val max = values.max().toFloat().coerceAtLeast(1f)
        val dx = size.width / (history.size - 1)
        val path = Path()
        var started = false
        history.forEachIndexed { i, v ->
            val x = i * dx
            if (v == null) {
                drawLine(lossColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 2f)
                started = false
            } else {
                val y = size.height - v / max * size.height
                if (started) path.lineTo(x, y) else path.moveTo(x, y)
                started = true
            }
        }
        drawPath(path, line, style = Stroke(width = 3f))
    }
}
