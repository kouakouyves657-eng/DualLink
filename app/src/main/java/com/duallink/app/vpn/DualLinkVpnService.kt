package com.duallink.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.duallink.app.MainActivity
import com.duallink.app.R
import com.duallink.app.core.AppLogger
import com.duallink.app.core.AppRuleMode
import com.duallink.app.core.NetworkKind
import com.duallink.app.core.NetworkStatsSnapshot
import com.duallink.app.core.SchedulerMode
import com.duallink.app.network.NetworkController
import com.duallink.app.rules.AppRulesRepository
import com.duallink.app.scheduler.ConnectionScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

class DualLinkVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.duallink.app.action.START"
        const val ACTION_STOP = "com.duallink.app.action.STOP"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "duallink_vpn_channel"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _stats = MutableStateFlow(
            mapOf(
                NetworkKind.WIFI to NetworkStatsSnapshot(NetworkKind.WIFI),
                NetworkKind.CELLULAR to NetworkStatsSnapshot(NetworkKind.CELLULAR)
            )
        )
        val stats: StateFlow<Map<NetworkKind, NetworkStatsSnapshot>> = _stats.asStateFlow()

        private val _nativeEngineActive = MutableStateFlow(false)
        val nativeEngineActive: StateFlow<Boolean> = _nativeEngineActive.asStateFlow()

        fun startService(context: Context) {
            val intent = Intent(context, DualLinkVpnService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, DualLinkVpnService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var networkController: NetworkController
    private lateinit var rulesRepo: AppRulesRepository
    private val scheduler = ConnectionScheduler()
    private val tun2SocksEngine: Tun2SocksEngine = NativeTun2SocksBridge()

    private var vpnInterface: ParcelFileDescriptor? = null
    private var socks5Server: LocalSocks5Server? = null
    private var monitorJob: Job? = null

    private val uidToRule = ConcurrentHashMap<Int, AppRuleMode>()
    private var dataLimitBytes: Long = 0L

    override fun onCreate() {
        super.onCreate()
        networkController = NetworkController(this)
        rulesRepo = AppRulesRepository(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopTunnel()
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startForegroundWithNotification("Starting DualLink...")
                serviceScope.launch { startTunnel() }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopTunnel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onRevoke() {
        AppLogger.log("VPN", "VPN permission revoked by system", isError = true)
        stopTunnel()
        stopSelf()
        super.onRevoke()
    }

    private suspend fun startTunnel() {
        if (_isRunning.value) return

        val rulesMap = rulesRepo.rulesMap.first()
        val mode = rulesRepo.schedulerMode.first()
        val limitMb = rulesRepo.dataLimitMb.first()
        dataLimitBytes = limitMb * 1024L * 1024L
        scheduler.mode = mode

        // Map package UIDs to rules
        uidToRule.clear()
        val pm = packageManager
        rulesMap.forEach { (pkg, rule) ->
            runCatching {
                val uid = pm.getApplicationInfo(pkg, 0).uid
                uidToRule[uid] = rule
            }
        }

        // Start requesting both Wi-Fi and Cellular
        networkController.onNetworksChanged = { networks ->
            setUnderlyingNetworks(networks.takeIf { it.isNotEmpty() })
        }
        networkController.start()
        setUnderlyingNetworks(networkController.getUnderlyingNetworks().takeIf { it.isNotEmpty() })

        // Start local SOCKS5 proxy
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val transport = DirectNetworkTransport(resolveDns = networkController::resolveHost)
        val server = LocalSocks5Server(
            connectivityManager = cm,
            networkController = networkController,
            scheduler = scheduler,
            transport = transport,
            getAppRule = { uid -> uidToRule[uid] ?: AppRuleMode.BOTH },
            protectTcp = { socket -> protect(socket) },
            protectUdp = { datagram -> protect(datagram) }
        )
        val socksPort = server.start()
        socks5Server = server

        // Build VPN interface (IPv4 + IPv6)
        val builder = Builder()
            .setSession("DualLink")
            .setMtu(1500)
            .addAddress("10.120.0.1", 24)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:120::1", 64)
            .addRoute("::", 0)
            .setBlocking(false)

        // Exclude DualLink itself to prevent loops
        runCatching { builder.addDisallowedApplication(packageName) }

        // Exclude user-selected apps (banking, UPI, games, etc.)
        rulesMap.filterValues { it == AppRuleMode.EXCLUDED }.keys.forEach { pkg ->
            runCatching { builder.addDisallowedApplication(pkg) }
        }

        val pfd = try {
            builder.establish()
        } catch (e: Exception) {
            AppLogger.log("VPN", "Failed to establish tunnel: ${e.message}", isError = true)
            stopTunnel()
            return
        }

        if (pfd == null) {
            AppLogger.log("VPN", "VPN interface returned null (permission missing?)", isError = true)
            stopTunnel()
            return
        }
        vpnInterface = pfd

        // Start native tun2socks engine if packaged
        val engineStarted = tun2SocksEngine.start(pfd.fd, 1500, "127.0.0.1", socksPort)
        _nativeEngineActive.value = engineStarted
        if (engineStarted) {
            AppLogger.log("Tunnel", "Started ${tun2SocksEngine.engineName} -> 127.0.0.1:$socksPort")
        } else {
            AppLogger.log(
                "Tunnel",
                "SOCKS5 proxy active on 127.0.0.1:$socksPort; native libtun2socks.so not bundled (see README).",
                isError = false
            )
        }

        _isRunning.value = true
        AppLogger.log("VPN", "DualLink tunnel started (${mode.title})")

        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            while (isActive && _isRunning.value) {
                networkController.refreshStats()
                val snapshot = networkController.stats.value
                _stats.value = snapshot

                // Optional data limit check (off when limitMb == 0)
                if (dataLimitBytes > 0 && networkController.totalBytesUsed() >= dataLimitBytes) {
                    AppLogger.log("Limit", "Data limit reached. Stopping DualLink.", isError = true)
                    stopTunnel()
                    stopSelf()
                    break
                }

                val wifiSpeed = formatRate(snapshot[NetworkKind.WIFI]?.speedBytesPerSec ?: 0L)
                val cellSpeed = formatRate(snapshot[NetworkKind.CELLULAR]?.speedBytesPerSec ?: 0L)
                updateNotification("Wi-Fi $wifiSpeed · Mobile $cellSpeed")
                delay(1000L)
            }
        }
    }

    private fun stopTunnel() {
        _isRunning.value = false
        _nativeEngineActive.value = false
        monitorJob?.cancel()
        monitorJob = null

        runCatching { tun2SocksEngine.stop() }
        runCatching { socks5Server?.close() }
        socks5Server = null

        runCatching { vpnInterface?.close() }
        vpnInterface = null

        networkController.stop()
        _stats.value = networkController.stats.value
        AppLogger.log("VPN", "DualLink stopped")
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vpn_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.vpn_channel_description)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DualLinkVpnService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("DualLink Active")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .build()
    }

    private fun startForegroundWithNotification(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun formatRate(bytesPerSec: Long): String {
        val kbps = bytesPerSec / 1024.0
        return if (kbps >= 1024.0) String.format("%.1f MB/s", kbps / 1024.0)
        else String.format("%.0f KB/s", kbps)
    }
}
