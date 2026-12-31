package com.duallink.app.scheduler

import com.duallink.app.core.AppRuleMode
import com.duallink.app.core.NetworkKind
import com.duallink.app.core.NetworkStatsSnapshot
import com.duallink.app.core.SchedulerMode
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure Kotlin connection scheduler.
 * - Keeps (appUid, host) affinity on the same network to avoid logouts.
 * - Respects per-app rules (Wi-Fi only, Mobile only, Both).
 * - Uses measured throughput, latency, errors, and active connection load.
 * - Fails over on network loss and clears stale affinity so traffic rebalances when it returns.
 */
class ConnectionScheduler(
    private val affinityTtlMs: Long = 5 * 60 * 1000L
) {
    private data class AffinityEntry(val kind: NetworkKind, val timestampMs: Long)

    private val affinity = ConcurrentHashMap<String, AffinityEntry>()

    @Volatile
    var mode: SchedulerMode = SchedulerMode.MAX_SPEED

    fun selectNetwork(
        appUid: Int,
        host: String,
        appRule: AppRuleMode,
        wifiStats: NetworkStatsSnapshot,
        cellularStats: NetworkStatsSnapshot,
        nowMs: Long = System.currentTimeMillis()
    ): NetworkKind? {
        val wifiUp = wifiStats.available
        val cellUp = cellularStats.available

        if (!wifiUp && !cellUp) return null

        // Enforce strict per-app network rule first
        when (appRule) {
            AppRuleMode.WIFI_ONLY -> return if (wifiUp) NetworkKind.WIFI else null
            AppRuleMode.MOBILE_ONLY -> return if (cellUp) NetworkKind.CELLULAR else null
            AppRuleMode.EXCLUDED -> return if (wifiUp) NetworkKind.WIFI else NetworkKind.CELLULAR
            AppRuleMode.BOTH -> Unit
        }

        // Single-network failover
        if (wifiUp && !cellUp) {
            updateAffinity(appUid, host, NetworkKind.WIFI, nowMs)
            return NetworkKind.WIFI
        }
        if (cellUp && !wifiUp) {
            updateAffinity(appUid, host, NetworkKind.CELLULAR, nowMs)
            return NetworkKind.CELLULAR
        }

        // Keep (appUid, host) sticky on the same network if still healthy
        val key = affinityKey(appUid, host)
        val existing = affinity[key]
        if (existing != null && (nowMs - existing.timestampMs) <= affinityTtlMs) {
            val stats = if (existing.kind == NetworkKind.WIFI) wifiStats else cellularStats
            if (stats.available) {
                affinity[key] = existing.copy(timestampMs = nowMs)
                return existing.kind
            }
        }

        // Score both networks according to the active mode
        val chosen = when (mode) {
            SchedulerMode.MAX_SPEED -> chooseByScore(wifiStats, cellularStats, speedWeight = 1.5, latencyWeight = 0.4, loadWeight = 1.2, errorWeight = 2.0)
            SchedulerMode.STABILITY -> chooseByScore(wifiStats, cellularStats, speedWeight = 0.3, latencyWeight = 2.0, loadWeight = 0.8, errorWeight = 4.0)
            SchedulerMode.WIFI_PREFERRED -> {
                val wifiOverloaded = wifiStats.activeConnections >= cellularStats.activeConnections + 6
                val wifiSlow = wifiStats.latencyMs > 250 && cellularStats.latencyMs in 1..120
                if (!wifiOverloaded && !wifiSlow && wifiStats.errorCount <= cellularStats.errorCount + 2) {
                    NetworkKind.WIFI
                } else {
                    chooseByScore(wifiStats, cellularStats, speedWeight = 1.0, latencyWeight = 1.0, loadWeight = 1.5, errorWeight = 2.5)
                }
            }
        }

        updateAffinity(appUid, host, chosen, nowMs)
        return chosen
    }

    fun onNetworkRestored(kind: NetworkKind) {
        // Clear affinity for the other network? Keep active sessions sticky, but expire old entries
        // so new flows can naturally rebalance across both networks.
        val now = System.currentTimeMillis()
        affinity.entries.removeIf { (_, entry) ->
            entry.kind != kind && (now - entry.timestampMs) > (affinityTtlMs / 3)
        }
    }

    fun clearAffinity() {
        affinity.clear()
    }

    private fun updateAffinity(appUid: Int, host: String, kind: NetworkKind, nowMs: Long) {
        affinity[affinityKey(appUid, host)] = AffinityEntry(kind, nowMs)
    }

    private fun affinityKey(appUid: Int, host: String): String = "$appUid:${host.lowercase()}"

    private fun chooseByScore(
        wifi: NetworkStatsSnapshot,
        cell: NetworkStatsSnapshot,
        speedWeight: Double,
        latencyWeight: Double,
        loadWeight: Double,
        errorWeight: Double
    ): NetworkKind {
        val wifiScore = score(wifi, speedWeight, latencyWeight, loadWeight, errorWeight)
        val cellScore = score(cell, speedWeight, latencyWeight, loadWeight, errorWeight)
        return if (wifiScore >= cellScore) NetworkKind.WIFI else NetworkKind.CELLULAR
    }

    private fun score(
        s: NetworkStatsSnapshot,
        speedWeight: Double,
        latencyWeight: Double,
        loadWeight: Double,
        errorWeight: Double
    ): Double {
        val speedMbps = s.speedBytesPerSec / (1024.0 * 1024.0 / 8.0)
        val effectiveLatency = if (s.latencyMs > 0) s.latencyMs.toDouble() else 40.0
        val speedTerm = speedMbps * speedWeight
        val latencyPenalty = (effectiveLatency / 50.0) * latencyWeight
        val loadPenalty = s.activeConnections * loadWeight
        val errorPenalty = s.errorCount * errorWeight
        return speedTerm - latencyPenalty - loadPenalty - errorPenalty
    }
}
