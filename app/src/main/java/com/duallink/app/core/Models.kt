package com.duallink.app.core

enum class NetworkKind(val label: String) {
    WIFI("Wi-Fi"),
    CELLULAR("Mobile")
}

enum class SchedulerMode(val title: String, val subtitle: String) {
    MAX_SPEED("Max speed", "Balance connections using throughput and load"),
    STABILITY("Stability", "Prefer lowest latency and fewest errors"),
    WIFI_PREFERRED("Wi-Fi preferred", "Use Wi-Fi unless saturated or slow")
}

enum class AppRuleMode(val label: String) {
    BOTH("Both"),
    WIFI_ONLY("Wi-Fi only"),
    MOBILE_ONLY("Mobile only"),
    EXCLUDED("Excluded")
}

data class NetworkStatsSnapshot(
    val kind: NetworkKind,
    val available: Boolean = false,
    val speedBytesPerSec: Long = 0L,
    val latencyMs: Long = 0L,
    val bytesTransferred: Long = 0L,
    val activeConnections: Int = 0,
    val errorCount: Int = 0,
    val lastUpdatedMs: Long = 0L
)

data class AppRuleEntry(
    val packageName: String,
    val label: String,
    val uid: Int,
    val rule: AppRuleMode,
    val isSuggestedExclude: Boolean = false
)

data class LogEntry(
    val timestampMs: Long,
    val tag: String,
    val message: String,
    val isError: Boolean = false
)
