package com.duallink.app.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.duallink.app.core.AppLogger
import com.duallink.app.core.NetworkKind
import com.duallink.app.core.NetworkStatsSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps both Wi-Fi and cellular networks active via ConnectivityManager.requestNetwork,
 * tracks live speed/latency/errors/byte counters, and resolves DNS per chosen network.
 */
class NetworkController(context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val networks = ConcurrentHashMap<NetworkKind, Network>()
    private val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()

    private val bytesTotal = ConcurrentHashMap<NetworkKind, AtomicLong>().apply {
        put(NetworkKind.WIFI, AtomicLong(0L))
        put(NetworkKind.CELLULAR, AtomicLong(0L))
    }
    private val lastSampleBytes = ConcurrentHashMap<NetworkKind, Long>().apply {
        put(NetworkKind.WIFI, 0L)
        put(NetworkKind.CELLULAR, 0L)
    }
    private val lastSampleTimeMs = AtomicLong(System.currentTimeMillis())

    private val activeConnections = ConcurrentHashMap<NetworkKind, AtomicInteger>().apply {
        put(NetworkKind.WIFI, AtomicInteger(0))
        put(NetworkKind.CELLULAR, AtomicInteger(0))
    }
    private val errorCounts = ConcurrentHashMap<NetworkKind, AtomicInteger>().apply {
        put(NetworkKind.WIFI, AtomicInteger(0))
        put(NetworkKind.CELLULAR, AtomicInteger(0))
    }
    private val latencyMs = ConcurrentHashMap<NetworkKind, AtomicLong>().apply {
        put(NetworkKind.WIFI, AtomicLong(0L))
        put(NetworkKind.CELLULAR, AtomicLong(0L))
    }

    private val _stats = MutableStateFlow(
        mapOf(
            NetworkKind.WIFI to NetworkStatsSnapshot(NetworkKind.WIFI),
            NetworkKind.CELLULAR to NetworkStatsSnapshot(NetworkKind.CELLULAR)
        )
    )
    val stats: StateFlow<Map<NetworkKind, NetworkStatsSnapshot>> = _stats.asStateFlow()

    var onNetworksChanged: ((Array<Network>) -> Unit)? = null

    fun start() {
        stop()
        requestTransport(NetworkKind.WIFI, NetworkCapabilities.TRANSPORT_WIFI)
        requestTransport(NetworkKind.CELLULAR, NetworkCapabilities.TRANSPORT_CELLULAR)
        AppLogger.log("Network", "Requested Wi-Fi and mobile data networks")
    }

    private fun requestTransport(kind: NetworkKind, transport: Int) {
        val request = NetworkRequest.Builder()
            .addTransportType(transport)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                networks[kind] = network
                AppLogger.log("Network", "${kind.label} available")
                notifyChanged()
            }

            override fun onLost(network: Network) {
                if (networks[kind] == network) {
                    networks.remove(kind)
                    AppLogger.log("Network", "${kind.label} lost", isError = true)
                    notifyChanged()
                }
            }
        }
        callbacks.add(callback)
        try {
            connectivityManager.requestNetwork(request, callback)
        } catch (e: Exception) {
            AppLogger.log("Network", "Failed to request ${kind.label}: ${e.javaClass.simpleName}", isError = true)
        }
    }

    fun stop() {
        callbacks.forEach { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        callbacks.clear()
        networks.clear()
        notifyChanged()
    }

    fun getNetwork(kind: NetworkKind): Network? = networks[kind]

    fun getUnderlyingNetworks(): Array<Network> = networks.values.toTypedArray()

    fun resolveHost(kind: NetworkKind, host: String): Array<InetAddress> {
        val network = networks[kind]
            ?: throw IllegalStateException("${kind.label} is not available for DNS lookup")
        return network.getAllByName(host)
    }

    fun recordBytes(kind: NetworkKind, bytes: Long) {
        if (bytes > 0) {
            bytesTotal[kind]?.addAndGet(bytes)
        }
    }

    fun recordConnectionStart(kind: NetworkKind) {
        activeConnections[kind]?.incrementAndGet()
    }

    fun recordConnectionEnd(kind: NetworkKind) {
        val counter = activeConnections[kind] ?: return
        if (counter.decrementAndGet() < 0) counter.set(0)
    }

    fun recordError(kind: NetworkKind) {
        errorCounts[kind]?.incrementAndGet()
    }

    fun recordLatency(kind: NetworkKind, rttMs: Long) {
        if (rttMs >= 0) {
            latencyMs[kind]?.set(rttMs)
        }
    }

    fun totalBytesUsed(): Long =
        (bytesTotal[NetworkKind.WIFI]?.get() ?: 0L) +
            (bytesTotal[NetworkKind.CELLULAR]?.get() ?: 0L)

    fun resetCounters() {
        NetworkKind.entries.forEach { kind ->
            bytesTotal[kind]?.set(0L)
            lastSampleBytes[kind] = 0L
            errorCounts[kind]?.set(0)
        }
        lastSampleTimeMs.set(System.currentTimeMillis())
        refreshStats()
    }

    fun refreshStats() {
        val now = System.currentTimeMillis()
        val elapsedMs = (now - lastSampleTimeMs.getAndSet(now)).coerceAtLeast(250L)

        val updated = NetworkKind.entries.associateWith { kind ->
            val currentBytes = bytesTotal[kind]?.get() ?: 0L
            val prevBytes = lastSampleBytes[kind] ?: 0L
            lastSampleBytes[kind] = currentBytes
            val speed = ((currentBytes - prevBytes).coerceAtLeast(0L) * 1000L) / elapsedMs

            NetworkStatsSnapshot(
                kind = kind,
                available = networks.containsKey(kind),
                speedBytesPerSec = speed,
                latencyMs = latencyMs[kind]?.get() ?: 0L,
                bytesTransferred = currentBytes,
                activeConnections = activeConnections[kind]?.get() ?: 0,
                errorCount = errorCounts[kind]?.get() ?: 0,
                lastUpdatedMs = now
            )
        }
        _stats.value = updated
    }

    private fun notifyChanged() {
        refreshStats()
        onNetworksChanged?.invoke(getUnderlyingNetworks())
    }
}
