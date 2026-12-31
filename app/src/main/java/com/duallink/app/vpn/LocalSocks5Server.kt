package com.duallink.app.vpn

import android.net.ConnectivityManager
import android.os.Build
import com.duallink.app.core.AppLogger
import com.duallink.app.core.AppRuleMode
import com.duallink.app.core.NetworkKind
import com.duallink.app.network.NetworkController
import com.duallink.app.scheduler.ConnectionScheduler
import java.io.Closeable
import java.io.DataInputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local SOCKS5 server bound strictly to 127.0.0.1.
 * Supports:
 * - No-auth handshake (0x05, 0x00)
 * - TCP CONNECT (0x01) for IPv4, IPv6, and domain names
 * - UDP ASSOCIATE (0x03) with full RFC 1928 UDP header encapsulation
 * - App UID lookup via ConnectivityManager.getConnectionOwnerUid (API 29+)
 */
class LocalSocks5Server(
    private val connectivityManager: ConnectivityManager,
    private val networkController: NetworkController,
    private val scheduler: ConnectionScheduler,
    private val transport: UpstreamTransport,
    private val getAppRule: (uid: Int) -> AppRuleMode,
    private val protectTcp: (Socket) -> Boolean,
    private val protectUdp: (DatagramSocket) -> Boolean
) : Closeable {

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        if (running.getAndSet(true)) return port
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        serverSocket = socket
        executor = Executors.newCachedThreadPool()

        executor?.execute {
            while (running.get()) {
                try {
                    val client = socket.accept()
                    executor?.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (running.get()) {
                        AppLogger.log("SOCKS5", "Accept error", isError = true)
                    }
                }
            }
        }
        AppLogger.log("SOCKS5", "Listening on 127.0.0.1:${socket.localPort}")
        return socket.localPort
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket?.close() }
        executor?.shutdownNow()
        serverSocket = null
        executor = null
    }

    private fun handleClient(client: Socket) {
        client.use { sock ->
            try {
                sock.soTimeout = 15_000
                val input = DataInputStream(sock.getInputStream())
                val output = sock.getOutputStream()

                // 1. Greeting
                val ver = input.readUnsignedByte()
                if (ver != 0x05) return
                val nMethods = input.readUnsignedByte()
                val methods = ByteArray(nMethods)
                input.readFully(methods)
                // Reply: NO AUTH (0x00)
                output.write(byteArrayOf(0x05, 0x00))
                output.flush()

                // 2. Request
                val reqVer = input.readUnsignedByte()
                val cmd = input.readUnsignedByte()
                input.readUnsignedByte() // RSV
                val atyp = input.readUnsignedByte()
                if (reqVer != 0x05) return

                val targetHost = readAddress(input, atyp)
                val targetPort = input.readUnsignedShort()

                when (cmd) {
                    0x01 -> handleTcpConnect(sock, input, output, targetHost, targetPort)
                    0x03 -> handleUdpAssociate(sock, output, targetHost, targetPort)
                    else -> sendReply(output, 0x07) // Command not supported
                }
            } catch (_: Exception) {
                // Keep quiet on normal client disconnects; never log traffic content
            }
        }
    }

    private fun handleTcpConnect(
        client: Socket,
        input: DataInputStream,
        output: OutputStream,
        host: String,
        port: Int
    ) {
        val uid = resolveOwnerUid(
            protocol = 6, // TCP
            local = client.localSocketAddress as? InetSocketAddress,
            remote = InetSocketAddress.createUnresolved(host, port)
        )
        val rule = getAppRule(uid)
        val statsMap = networkController.stats.value
        val wifiStats = statsMap[NetworkKind.WIFI] ?: return sendReply(output, 0x03)
        val cellStats = statsMap[NetworkKind.CELLULAR] ?: return sendReply(output, 0x03)

        val chosenKind = scheduler.selectNetwork(uid, host, rule, wifiStats, cellStats)
            ?: return sendReply(output, 0x03)
        val network = networkController.getNetwork(chosenKind)
            ?: return sendReply(output, 0x03)

        val connectStart = System.currentTimeMillis()
        networkController.recordConnectionStart(chosenKind)
        val upstream = try {
            transport.openTcp(host, port, chosenKind, network, protectTcp)
        } catch (e: Exception) {
            networkController.recordError(chosenKind)
            networkController.recordConnectionEnd(chosenKind)
            sendReply(output, 0x05) // Connection refused / unreachable
            return
        }

        networkController.recordLatency(chosenKind, System.currentTimeMillis() - connectStart)
        sendReply(output, 0x00) // Succeeded

        upstream.use { remote ->
            try {
                client.soTimeout = 0
                val t1 = executor?.submit {
                    relay(input, remote.getOutputStream(), chosenKind)
                }
                relay(remote.getInputStream(), output, chosenKind)
                t1?.get()
            } catch (_: Exception) {
                // Connection closed
            } finally {
                networkController.recordConnectionEnd(chosenKind)
            }
        }
    }

    private fun handleUdpAssociate(
        controlSocket: Socket,
        output: OutputStream,
        requestedHost: String,
        requestedPort: Int
    ) {
        val relaySocket = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        relaySocket.use { localUdp ->
            val boundPort = localUdp.localPort
            // Reply with local relay address so tun2socks sends UDP packets here
            val reply = ByteArray(10)
            reply[0] = 0x05
            reply[1] = 0x00
            reply[2] = 0x00
            reply[3] = 0x01 // IPv4 127.0.0.1
            reply[4] = 127
            reply[5] = 0
            reply[6] = 0
            reply[7] = 1
            reply[8] = ((boundPort shr 8) and 0xFF).toByte()
            reply[9] = (boundPort and 0xFF).toByte()
            output.write(reply)
            output.flush()

            localUdp.soTimeout = 10_000
            val buf = ByteArray(65535)
            val statsMap = networkController.stats.value
            val wifiStats = statsMap[NetworkKind.WIFI] ?: return
            val cellStats = statsMap[NetworkKind.CELLULAR] ?: return

            val uid = resolveOwnerUid(
                protocol = 17, // UDP
                local = controlSocket.localSocketAddress as? InetSocketAddress,
                remote = InetSocketAddress.createUnresolved(requestedHost, requestedPort)
            )
            val rule = getAppRule(uid)

            while (running.get() && !controlSocket.isClosed) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    localUdp.receive(pkt)
                    if (pkt.length < 7) continue

                    val parsed = parseSocks5UdpHeader(pkt.data, pkt.length) ?: continue
                    val chosenKind = scheduler.selectNetwork(uid, parsed.host, rule, wifiStats, cellStats)
                        ?: continue
                    val network = networkController.getNetwork(chosenKind) ?: continue

                    transport.openUdp(chosenKind, network, protectUdp).use { outUdp ->
                        val resolved = networkController.resolveHost(chosenKind, parsed.host).firstOrNull()
                            ?: return@use
                        outUdp.soTimeout = 4_000
                        val sendPkt = DatagramPacket(
                            parsed.payload,
                            parsed.payload.size,
                            resolved,
                            parsed.port
                        )
                        val t0 = System.currentTimeMillis()
                        outUdp.send(sendPkt)
                        networkController.recordBytes(chosenKind, parsed.payload.size.toLong())

                        val respBuf = ByteArray(65535)
                        val respPkt = DatagramPacket(respBuf, respBuf.size)
                        outUdp.receive(respPkt)
                        networkController.recordLatency(chosenKind, System.currentTimeMillis() - t0)
                        networkController.recordBytes(chosenKind, respPkt.length.toLong())

                        val wrapped = wrapSocks5UdpResponse(
                            respPkt.address,
                            respPkt.port,
                            respPkt.data,
                            respPkt.length
                        )
                        localUdp.send(DatagramPacket(wrapped, wrapped.size, pkt.address, pkt.port))
                    }
                } catch (_: Exception) {
                    // Timeout or socket closed
                }
            }
        }
    }

    private fun relay(input: java.io.InputStream, output: OutputStream, kind: NetworkKind) {
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
            output.flush()
            networkController.recordBytes(kind, read.toLong())
        }
    }

    private fun resolveOwnerUid(
        protocol: Int,
        local: InetSocketAddress?,
        remote: InetSocketAddress?
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        if (local == null || remote == null) return -1
        return try {
            connectivityManager.getConnectionOwnerUid(protocol, local, remote)
        } catch (_: Exception) {
            -1
        }
    }

    private fun readAddress(input: DataInputStream, atyp: Int): String = when (atyp) {
        0x01 -> {
            val ip = ByteArray(4)
            input.readFully(ip)
            InetAddress.getByAddress(ip).hostAddress ?: "0.0.0.0"
        }
        0x03 -> {
            val len = input.readUnsignedByte()
            val domain = ByteArray(len)
            input.readFully(domain)
            String(domain, Charsets.US_ASCII)
        }
        0x04 -> {
            val ip = ByteArray(16)
            input.readFully(ip)
            InetAddress.getByAddress(ip).hostAddress ?: "::"
        }
        else -> throw IllegalArgumentException("Unsupported ATYP: $atyp")
    }

    private fun sendReply(output: OutputStream, status: Int) {
        val reply = byteArrayOf(0x05, status.toByte(), 0x00, 0x01, 0, 0, 0, 0, 0, 0)
        output.write(reply)
        output.flush()
    }

    private data class UdpPacketParsed(val host: String, val port: Int, val payload: ByteArray)

    private fun parseSocks5UdpHeader(data: ByteArray, length: Int): UdpPacketParsed? {
        if (length < 4 || data[2].toInt() != 0) return null // Fragmentation not supported
        val atyp = data[3].toInt() and 0xFF
        var offset = 4
        val host = when (atyp) {
            0x01 -> {
                if (length < offset + 4 + 2) return null
                val ip = data.copyOfRange(offset, offset + 4)
                offset += 4
                InetAddress.getByAddress(ip).hostAddress ?: return null
            }
            0x03 -> {
                val len = data[offset].toInt() and 0xFF
                offset += 1
                if (length < offset + len + 2) return null
                val name = String(data, offset, len, Charsets.US_ASCII)
                offset += len
                name
            }
            0x04 -> {
                if (length < offset + 16 + 2) return null
                val ip = data.copyOfRange(offset, offset + 16)
                offset += 16
                InetAddress.getByAddress(ip).hostAddress ?: return null
            }
            else -> return null
        }
        val port = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        offset += 2
        val payload = data.copyOfRange(offset, length)
        return UdpPacketParsed(host, port, payload)
    }

    private fun wrapSocks5UdpResponse(
        addr: InetAddress,
        port: Int,
        payload: ByteArray,
        payloadLength: Int
    ): ByteArray {
        val raw = addr.address
        val atyp: Byte = if (raw.size == 16) 0x04 else 0x01
        val out = ByteArray(4 + raw.size + 2 + payloadLength)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = atyp
        System.arraycopy(raw, 0, out, 4, raw.size)
        out[4 + raw.size] = ((port shr 8) and 0xFF).toByte()
        out[5 + raw.size] = (port and 0xFF).toByte()
        System.arraycopy(payload, 0, out, 6 + raw.size, payloadLength)
        return out
    }
}
