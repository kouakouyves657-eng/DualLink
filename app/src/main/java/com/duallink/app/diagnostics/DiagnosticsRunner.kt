package com.duallink.app.diagnostics

import com.duallink.app.core.NetworkKind
import com.duallink.app.network.NetworkController
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.Socket

data class DiagnosticReport(
    val wifiLatencyMs: Long? = null,
    val cellularLatencyMs: Long? = null,
    val wifiDnsOk: Boolean = false,
    val cellularDnsOk: Boolean = false,
    val ipv6AvailableOnWifi: Boolean = false,
    val ipv6AvailableOnCellular: Boolean = false,
    val summary: String = ""
)

object DiagnosticsRunner {

    fun run(networkController: NetworkController): DiagnosticReport {
        val wifiLat = measureTcpLatency(networkController, NetworkKind.WIFI, "1.1.1.1", 443)
        val cellLat = measureTcpLatency(networkController, NetworkKind.CELLULAR, "1.1.1.1", 443)

        val wifiAddrs = runCatching { networkController.resolveHost(NetworkKind.WIFI, "example.com") }.getOrNull()
        val cellAddrs = runCatching { networkController.resolveHost(NetworkKind.CELLULAR, "example.com") }.getOrNull()

        val wifiV6 = wifiAddrs?.any { it is Inet6Address } == true
        val cellV6 = cellAddrs?.any { it is Inet6Address } == true

        val summary = buildString {
            append("Wi-Fi: ${wifiLat?.let { "${it} ms" } ?: "indisponible"}")
            append(" | Mobile: ${cellLat?.let { "${it} ms" } ?: "indisponible"}")
            append(" | DNS W/M: ${if (wifiAddrs != null) "OK" else "ERR"}/${if (cellAddrs != null) "OK" else "ERR"}")
            append(" | IPv6 W/M: ${if (wifiV6) "Oui" else "Non"}/${if (cellV6) "Oui" else "Non"}")
        }

        return DiagnosticReport(
            wifiLatencyMs = wifiLat,
            cellularLatencyMs = cellLat,
            wifiDnsOk = wifiAddrs != null,
            cellularDnsOk = cellAddrs != null,
            ipv6AvailableOnWifi = wifiV6,
            ipv6AvailableOnCellular = cellV6,
            summary = summary
        )
    }

    private fun measureTcpLatency(
        networkController: NetworkController,
        kind: NetworkKind,
        host: String,
        port: Int
    ): Long? {
        val network = networkController.getNetwork(kind) ?: return null
        val socket = Socket()
        return try {
            network.bindSocket(socket)
            val start = System.currentTimeMillis()
            socket.connect(InetSocketAddress(host, port), 3500)
            System.currentTimeMillis() - start
        } catch (_: Exception) {
            null
        } finally {
            runCatching { socket.close() }
        }
    }
}
