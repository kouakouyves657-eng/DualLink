package com.duallink.app.vpn

import android.net.Network
import com.duallink.app.core.NetworkKind
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Optional client transport for the DualLink VPS bonding relay server.
 * Sends traffic over either Wi-Fi or mobile data to the same VPS so all connections
 * share a single public IP address.
 */
class BondingRelayTransport(
    private val serverHost: String,
    private val serverPort: Int,
    private val authKey: String,
    private val fallback: DirectNetworkTransport,
    private val connectTimeoutMs: Int = 8000
) : UpstreamTransport {

    override fun openTcp(
        host: String,
        port: Int,
        kind: NetworkKind,
        network: Network,
        protect: (Socket) -> Boolean
    ): Socket {
        val socket = Socket()
        try {
            if (!protect(socket)) {
                throw IllegalStateException("VpnService.protect() failed for bonding TCP socket")
            }
            network.bindSocket(socket)
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(serverHost, serverPort), connectTimeoutMs)

            val out = DataOutputStream(socket.getOutputStream())
            val keyBytes = authKey.toByteArray(Charsets.UTF_8)
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            out.writeShort(keyBytes.size)
            out.write(keyBytes)
            out.writeByte(0x01) // TCP connect
            out.writeShort(hostBytes.size)
            out.write(hostBytes)
            out.writeShort(port)
            out.flush()

            val status = DataInputStream(socket.getInputStream()).readUnsignedByte()
            if (status != 0x00) {
                throw IllegalStateException("Bonding server rejected connection (status=$status)")
            }
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    override fun openUdp(
        kind: NetworkKind,
        network: Network,
        protect: (DatagramSocket) -> Boolean
    ): DatagramSocket {
        // UDP falls back to direct bound socket in this lightweight relay version
        return fallback.openUdp(kind, network, protect)
    }

    override fun close() = Unit
}
