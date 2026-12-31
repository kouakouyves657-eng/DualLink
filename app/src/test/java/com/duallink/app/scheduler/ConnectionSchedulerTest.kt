package com.duallink.app.scheduler

import com.duallink.app.core.AppRuleMode
import com.duallink.app.core.NetworkKind
import com.duallink.app.core.NetworkStatsSnapshot
import com.duallink.app.core.SchedulerMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionSchedulerTest {

    @Test
    fun returnsNullWhenBothNetworksUnavailable() {
        val scheduler = ConnectionScheduler()
        val chosen = scheduler.selectNetwork(
            appUid = 1000,
            host = "example.com",
            appRule = AppRuleMode.BOTH,
            wifiStats = NetworkStatsSnapshot(NetworkKind.WIFI, available = false),
            cellularStats = NetworkStatsSnapshot(NetworkKind.CELLULAR, available = false)
        )
        assertNull(chosen)
    }

    @Test
    fun respectsPerAppWifiOnlyRule() {
        val scheduler = ConnectionScheduler()
        val chosen = scheduler.selectNetwork(
            appUid = 1001,
            host = "example.com",
            appRule = AppRuleMode.WIFI_ONLY,
            wifiStats = NetworkStatsSnapshot(NetworkKind.WIFI, available = false),
            cellularStats = NetworkStatsSnapshot(NetworkKind.CELLULAR, available = true)
        )
        assertNull(chosen)
    }

    @Test
    fun respectsPerAppMobileOnlyRule() {
        val scheduler = ConnectionScheduler()
        val chosen = scheduler.selectNetwork(
            appUid = 1002,
            host = "example.com",
            appRule = AppRuleMode.MOBILE_ONLY,
            wifiStats = NetworkStatsSnapshot(NetworkKind.WIFI, available = true),
            cellularStats = NetworkStatsSnapshot(NetworkKind.CELLULAR, available = true)
        )
        assertEquals(NetworkKind.CELLULAR, chosen)
    }

    @Test
    fun keepsAppHostAffinityOnSameNetwork() {
        val scheduler = ConnectionScheduler()
        val now = 1_000_000L
        val first = scheduler.selectNetwork(
            appUid = 2000,
            host = "api.bank.test",
            appRule = AppRuleMode.BOTH,
            wifiStats = NetworkStatsSnapshot(NetworkKind.WIFI, available = true, speedBytesPerSec = 5_000_000L, latencyMs = 20),
            cellularStats = NetworkStatsSnapshot(NetworkKind.CELLULAR, available = true, speedBytesPerSec = 1_000_000L, latencyMs = 80),
            nowMs = now
        )
        // Even if cellular becomes much faster shortly after, affinity keeps same app+host on Wi-Fi
        val second = scheduler.selectNetwork(
            appUid = 2000,
            host = "api.bank.test",
            appRule = AppRuleMode.BOTH,
            wifiStats = NetworkStatsSnapshot(NetworkKind.WIFI, available = true, speedBytesPerSec = 500_000L, latencyMs = 60),
            cellularStats = NetworkStatsSnapshot(NetworkKind.CELLULAR, available = true, speedBytesPerSec = 10_000_000L, latencyMs = 15),
            nowMs = now + 5_000L
        )
        assertEquals(NetworkKind.WIFI, first)
        assertEquals(first, second)
    }

    @Test
    fun failsOverWhenPreferredNetworkDrops() {
        val scheduler = ConnectionScheduler()
        val chosen = scheduler.selectNetwork(
            appUid = 3000,
            host = "example.com",
            appRule = AppRuleMode.BOTH,
            wifiStats = NetworkStatsSnapshot(NetworkKind.WIFI, available = false),
            cellularStats = NetworkStatsSnapshot(NetworkKind.CELLULAR, available = true)
        )
        assertEquals(NetworkKind.CELLULAR, chosen)
    }

    @Test
    fun stabilityModePrefersLowerLatencyAndErrors() {
        val scheduler = ConnectionScheduler().apply { mode = SchedulerMode.STABILITY }
        val chosen = scheduler.selectNetwork(
            appUid = 4000,
            host = "call.example.com",
            appRule = AppRuleMode.BOTH,
            wifiStats = NetworkStatsSnapshot(NetworkKind.WIFI, available = true, speedBytesPerSec = 8_000_000L, latencyMs = 180, errorCount = 5),
            cellularStats = NetworkStatsSnapshot(NetworkKind.CELLULAR, available = true, speedBytesPerSec = 2_000_000L, latencyMs = 30, errorCount = 0)
        )
        assertEquals(NetworkKind.CELLULAR, chosen)
    }
}
