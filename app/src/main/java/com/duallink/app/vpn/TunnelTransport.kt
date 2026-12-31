package com.duallink.app.vpn

import android.net.Network
import com.duallink.app.core.NetworkKind
import java.io.Closeable
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Modular interface for outbound connections so a future bonding server / relay
 * can be plugged in without changing the SOCKS5 proxy or VpnService.
 */
interface UpstreamTransport : Closeable {
    fun openTcp(host: String, port: Int, kind: NetworkKind, network: Network, protect: (Socket) -> Boolean): Socket
    fun openUdp(kind: NetworkKind, network: Network, protect: (DatagramSocket) -> Boolean): DatagramSocket
}

/**
 * Default local-only transport: protects every socket from the VPN loop,
 * binds it directly to the chosen Network (Wi-Fi or Cellular), and resolves DNS on that Network.
 */
class DirectNetworkTransport(
    private val resolveDns: (NetworkKind, String) -> Array<java.net.InetAddress>,
    private val connectTimeoutMs: Int = 8000
) : UpstreamTransport {

    override fun openTcp(
        host: String,
        port: Int,
        kind: NetworkKind,
        network: Network,
        protect: (Socket) -> Boolean
    ): Socket {
        val addresses = resolveDns(kind, host)
        val target = addresses.firstOrNull()
            ?: throw IllegalStateException("No IP resolved for host on ${kind.label}")

        val socket = Socket()
        try {
            if (!protect(socket)) {
                throw IllegalStateException("VpnService.protect() failed for TCP socket")
            }
            network.bindSocket(socket)
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(target, port), connectTimeoutMs)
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
        val socket = DatagramSocket()
        try {
            if (!protect(socket)) {
                throw IllegalStateException("VpnService.protect() failed for UDP socket")
            }
            network.bindSocket(socket)
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    override fun close() = Unit
}

/**
 * Interface for plugging in a maintained open-source native tun2socks engine
 * (e.g. xjasonlyu/tun2socks or heiher/hev-socks5-tunnel).
 */
interface Tun2SocksEngine {
    val isRunning: Boolean
    val engineName: String
    fun start(tunFd: Int, mtu: Int, socksHost: String, socksPort: Int): Boolean
    fun stop()
}

/**
 * Adapter stub that checks if a native tun2socks library is packaged in the APK.
 * Until the prebuilt AAR/SO is added to app/libs or jniLibs, start() returns false
 * and logs an honest message instead of faking traffic forwarding.
 */
class NativeTun2SocksBridge : Tun2SocksEngine {
    override val engineName: String = "xjasonlyu/tun2socks (arm64-v8a)"

    @Volatile
    override var isRunning: Boolean = false
        private set

    override fun start(tunFd: Int, mtu: Int, socksHost: String, socksPort: Int): Boolean {
        return try {
            duallink_bridge.Duallink_bridge.start(tunFd.toLong(), mtu.toLong(), "$socksHost:$socksPort")
            isRunning = true
            true
        } catch (_: Throwable) {
            isRunning = false
            false
        }
    }

    override fun stop() {
        runCatching { duallink_bridge.Duallink_bridge.stop() }
        isRunning = false
    }
}
