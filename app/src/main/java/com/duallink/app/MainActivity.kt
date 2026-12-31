package com.duallink.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.duallink.app.core.AppLogger
import com.duallink.app.core.AppRuleEntry
import com.duallink.app.core.AppRuleMode
import com.duallink.app.core.NetworkKind
import com.duallink.app.core.NetworkStatsSnapshot
import com.duallink.app.core.SchedulerMode
import com.duallink.app.downloader.DownloadStatus
import com.duallink.app.downloader.DownloadTask
import com.duallink.app.ui.theme.DualLinkTheme
import com.duallink.app.vpn.DualLinkVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var sharedUrlState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShareIntent(intent)

        setContent {
            DualLinkTheme {
                DualLinkApp(
                    sharedUrl = sharedUrlState.value,
                    onConsumeSharedUrl = { sharedUrlState.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
            if (!text.isNullOrBlank() && (text.startsWith("http://") || text.startsWith("https://"))) {
                sharedUrlState.value = text
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DualLinkApp(
    sharedUrl: String?,
    onConsumeSharedUrl: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as DualLinkApplication
    val scope = rememberCoroutineScope()

    val isRunning by DualLinkVpnService.isRunning.collectAsState()
    val stats by DualLinkVpnService.stats.collectAsState()
    val nativeActive by DualLinkVpnService.nativeEngineActive.collectAsState()
    val logs by AppLogger.logs.collectAsState()
    val downloads by app.downloadManager.tasks.collectAsState()

    val onboardingDone by app.rulesRepository.isOnboardingDone.collectAsState(initial = true)
    val schedulerMode by app.rulesRepository.schedulerMode.collectAsState(initial = SchedulerMode.MAX_SPEED)
    val dataLimitMb by app.rulesRepository.dataLimitMb.collectAsState(initial = 0L)
    val rulesMap by app.rulesRepository.rulesMap.collectAsState(initial = emptyMap())

    var selectedTab by remember { mutableIntStateOf(0) }
    var installedApps by remember { mutableStateOf<List<AppRuleEntry>>(emptyList()) }
    var showOnboardingDialog by remember { mutableStateOf(false) }

    LaunchedEffect(rulesMap) {
        installedApps = withContext(Dispatchers.IO) {
            app.rulesRepository.loadInstalledApps(rulesMap)
        }
    }

    LaunchedEffect(onboardingDone, installedApps) {
        if (!onboardingDone && installedApps.isNotEmpty()) {
            showOnboardingDialog = true
        }
    }

    LaunchedEffect(sharedUrl) {
        if (sharedUrl != null) {
            selectedTab = 2
            app.downloadManager.enqueue(sharedUrl)
            onConsumeSharedUrl()
        }
    }

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            DualLinkVpnService.startService(context)
        } else {
            AppLogger.log("VPN", "User denied VPN permission", isError = true)
        }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun toggleVpn() {
        if (isRunning) {
            DualLinkVpnService.stopService(context)
        } else {
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                DualLinkVpnService.startService(context)
            }
        }
    }

    if (showOnboardingDialog) {
        OnboardingExcludeDialog(
            apps = installedApps.filter { it.isSuggestedExclude }.ifEmpty { installedApps.take(12) },
            onSave = { selectedPkgs ->
                scope.launch {
                    selectedPkgs.forEach { pkg ->
                        app.rulesRepository.setAppRule(pkg, AppRuleMode.EXCLUDED)
                    }
                    app.rulesRepository.setOnboardingDone(true)
                    showOnboardingDialog = false
                }
            },
            onSkip = {
                scope.launch {
                    app.rulesRepository.setOnboardingDone(true)
                    showOnboardingDialog = false
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "DualLink",
                        fontWeight = FontWeight.Bold
                    )
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.Speed, contentDescription = "Home") },
                    label = { Text("Home") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Apps, contentDescription = "Apps") },
                    label = { Text("Apps") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Download, contentDescription = "Downloads") },
                    label = { Text("Downloads") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.AutoMirrored.Filled.ListAlt, contentDescription = "Logs") },
                    label = { Text("Logs") }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (selectedTab) {
                0 -> HomeScreen(
                    isRunning = isRunning,
                    nativeEngineActive = nativeActive,
                    wifi = stats[NetworkKind.WIFI] ?: NetworkStatsSnapshot(NetworkKind.WIFI),
                    cellular = stats[NetworkKind.CELLULAR] ?: NetworkStatsSnapshot(NetworkKind.CELLULAR),
                    schedulerMode = schedulerMode,
                    dataLimitMb = dataLimitMb,
                    onToggleVpn = ::toggleVpn,
                    onModeSelected = { mode ->
                        scope.launch { app.rulesRepository.setSchedulerMode(mode) }
                    },
                    onDataLimitChanged = { limit ->
                        scope.launch { app.rulesRepository.setDataLimitMb(limit) }
                    },
                    onOpenBatterySettings = {
                        val pm = context.getSystemService(PowerManager::class.java)
                        val intent = if (!pm.isIgnoringBatteryOptimizations(context.packageName)) {
                            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                data = Uri.parse("package:${context.packageName}")
                            }
                        } else {
                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        }
                        runCatching { context.startActivity(intent) }
                    }
                )
                1 -> AppsScreen(
                    apps = installedApps,
                    onRuleChanged = { pkg, rule ->
                        scope.launch { app.rulesRepository.setAppRule(pkg, rule) }
                    }
                )
                2 -> DownloadsScreen(
                    downloads = downloads,
                    onAddDownload = { url -> app.downloadManager.enqueue(url) },
                    onPause = { id -> app.downloadManager.pause(id) },
                    onResume = { id -> app.downloadManager.start(id) }
                )
                3 -> LogsScreen(
                    logs = logs,
                    onClear = { AppLogger.clear() }
                )
            }
        }
    }
}

@Composable
private fun HomeScreen(
    isRunning: Boolean,
    nativeEngineActive: Boolean,
    wifi: NetworkStatsSnapshot,
    cellular: NetworkStatsSnapshot,
    schedulerMode: SchedulerMode,
    dataLimitMb: Long,
    onToggleVpn: () -> Unit,
    onModeSelected: (SchedulerMode) -> Unit,
    onDataLimitChanged: (Long) -> Unit,
    onOpenBatterySettings: () -> Unit
) {
    val combinedSpeed = wifi.speedBytesPerSec + cellular.speedBytesPerSec
    val totalUsed = wifi.bytesTransferred + cellular.bytesTransferred
    var limitInput by remember(dataLimitMb) { mutableStateOf(if (dataLimitMb > 0) dataLimitMb.toString() else "") }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (isRunning) "Tunnel Active" else "Tunnel Stopped",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Combined: ${formatSpeed(combinedSpeed)}  ·  Used: ${formatBytes(totalUsed)}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (isRunning && !nativeEngineActive) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = "Note: SOCKS5 proxy is running locally. Native libtun2socks.so is not bundled in this build (see README).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = onToggleVpn,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRunning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Text(if (isRunning) "Stop DualLink" else "Start DualLink")
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                NetworkCard(snapshot = wifi, modifier = Modifier.weight(1f))
                NetworkCard(snapshot = cellular, modifier = Modifier.weight(1f))
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Scheduler Mode", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SchedulerMode.entries.forEach { mode ->
                            FilterChip(
                                selected = schedulerMode == mode,
                                onClick = { onModeSelected(mode) },
                                label = { Text(mode.title) }
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = schedulerMode.subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Optional Data Limit (MB, 0 = Off)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = limitInput,
                            onValueChange = { limitInput = it.filter(Char::isDigit) },
                            placeholder = { Text("Off") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(onClick = {
                            onDataLimitChanged(limitInput.toLongOrNull() ?: 0L)
                        }) {
                            Text("Save")
                        }
                    }
                }
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Battery Optimization", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Allow DualLink to run in the background without Android killing the Wi-Fi + mobile tunnel.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onOpenBatterySettings) {
                        Text("Disable Battery Optimization")
                    }
                }
            }
        }
    }
}

@Composable
private fun NetworkCard(snapshot: NetworkStatsSnapshot, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = snapshot.kind.label,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = if (snapshot.available) "Connected" else "Unavailable",
                style = MaterialTheme.typography.labelSmall,
                color = if (snapshot.available) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error
            )
            Spacer(Modifier.height(8.dp))
            Text(formatSpeed(snapshot.speedBytesPerSec), style = MaterialTheme.typography.titleMedium)
            Text(
                text = "Latency: ${if (snapshot.latencyMs > 0) "${snapshot.latencyMs} ms" else "—"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Used: ${formatBytes(snapshot.bytesTransferred)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun AppsScreen(
    apps: List<AppRuleEntry>,
    onRuleChanged: (String, AppRuleMode) -> Unit
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(apps, key = { it.packageName }) { entry ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(entry.label, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = entry.packageName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AppRuleMode.entries.forEach { mode ->
                            FilterChip(
                                selected = entry.rule == mode,
                                onClick = { onRuleChanged(entry.packageName, mode) },
                                label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadsScreen(
    downloads: List<DownloadTask>,
    onAddDownload: (String) -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit
) {
    var urlInput by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                placeholder = { Text("Paste download URL (https://...)") },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    if (urlInput.isNotBlank()) {
                        onAddDownload(urlInput.trim())
                        urlInput = ""
                    }
                }
            ) {
                Text("Add")
            }
        }

        if (downloads.isEmpty()) {
            Text(
                text = "Share a link from your browser to DualLink or paste a URL above to download across Wi-Fi and mobile data.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(downloads, key = { it.id }) { task ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(task.fileName, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${task.status}  ·  ${formatBytes(task.downloadedBytes)}" +
                                    if (task.totalBytes > 0) " / ${formatBytes(task.totalBytes)}" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (task.totalBytes > 0) {
                                Spacer(Modifier.height(6.dp))
                                LinearProgressIndicator(
                                    progress = { (task.downloadedBytes.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            task.sha256?.let { hash ->
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "SHA-256: ${hash.take(20)}…",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            task.error?.let { err ->
                                Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (task.status == DownloadStatus.RUNNING) {
                                    OutlinedButton(onClick = { onPause(task.id) }) { Text("Pause") }
                                } else if (task.status == DownloadStatus.PAUSED || task.status == DownloadStatus.FAILED) {
                                    OutlinedButton(onClick = { onResume(task.id) }) { Text("Resume") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogsScreen(
    logs: List<com.duallink.app.core.LogEntry>,
    onClear: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Event Logs (No traffic content)", style = MaterialTheme.typography.titleSmall)
            TextButton(onClick = onClear) { Text("Clear") }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(logs.reversed()) { entry ->
                Text(
                    text = "[${entry.tag}] ${entry.message}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = if (entry.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun OnboardingExcludeDialog(
    apps: List<AppRuleEntry>,
    onSave: (Set<String>) -> Unit,
    onSkip: () -> Unit
) {
    val checked = remember {
        mutableStateMapOf<String, Boolean>().apply {
            apps.forEach { put(it.packageName, it.isSuggestedExclude) }
        }
    }

    AlertDialog(
        onDismissRequest = onSkip,
        title = { Text("Exclude sensitive apps") },
        text = {
            Column {
                Text(
                    "Pick banking, UPI, and game apps to bypass DualLink and use your normal connection.",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(modifier = Modifier.height(220.dp)) {
                    items(apps, key = { it.packageName }) { entry ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Checkbox(
                                checked = checked[entry.packageName] == true,
                                onCheckedChange = { checked[entry.packageName] = it }
                            )
                            Text(entry.label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(checked.filterValues { it }.keys) }) {
                Text("Exclude Selected")
            }
        },
        dismissButton = {
            TextButton(onClick = onSkip) {
                Text("Skip")
            }
        }
    )
}

private fun formatSpeed(bytesPerSec: Long): String {
    val kbps = bytesPerSec / 1024.0
    return if (kbps >= 1024.0) String.format("%.2f MB/s", kbps / 1024.0)
    else String.format("%.0f KB/s", kbps)
}

private fun formatBytes(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) String.format("%.2f GB", mb / 1024.0)
    else if (mb >= 1.0) String.format("%.1f MB", mb)
    else String.format("%.0f KB", bytes / 1024.0)
}
