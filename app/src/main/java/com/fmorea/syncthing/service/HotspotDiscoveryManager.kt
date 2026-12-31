package com.fmorea.syncthing.service

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight UDP unicast + broadcast peer discovery specifically designed to work across
 * Android Wi-Fi hotspots (SoftAP), where kernel/firmware often drops multicast and broadcast
 * frames used by Syncthing's built-in local discovery.
 *
 * Clients send unicast probes directly to the hotspot gateway IP (the phone hosting the AP),
 * which immediately replies in unicast with its own Syncthing Device ID and TCP listen port.
 */
class HotspotDiscoveryManager(
    private val context: Context
) {
    companion object {
        private const val TAG = "HotspotDiscovery"

        const val ACTION_PEER_DISCOVERED = "com.fmorea.syncthing.action.PEER_DISCOVERED"
        const val EXTRA_DEVICE_ID = "device_id"
        const val EXTRA_DIRECT_ADDRESS = "direct_address"

        const val DISCOVERY_PORT = 21028
        private const val PROTOCOL_PREFIX = "ETHERMESH_DISCOVER|1|"
        private const val ANNOUNCE_INTERVAL_MS = 5000L
        private const val SOCKET_TIMEOUT_MS = 2000
        private const val DEFAULT_SYNCTHING_PORT = 22000
        private const val DEBUG_SYNCTHING_PORT = 22001

        // Standard Syncthing device ID format: 8 groups of 7 base32 chars separated by hyphens (63 chars).
        private val DEVICE_ID_REGEX = Regex("^[A-Z0-9-]{50,65}$")

        @JvmStatic
        fun resolveLocalTcpPort(context: Context, restApi: RestApi?): Int {
            val defaultPort = if (Constants.isDebuggable(context)) DEBUG_SYNCTHING_PORT else DEFAULT_SYNCTHING_PORT
            val options = restApi?.options ?: return defaultPort
            val listenAddresses = options.listenAddresses ?: return defaultPort
            for (rawAddr in listenAddresses) {
                if (rawAddr.isNullOrBlank()) continue
                val addr = rawAddr.trim()
                if (addr.equals("default", ignoreCase = true)) {
                    return defaultPort
                }
                if (addr.startsWith("tcp://") || addr.startsWith("tcp4://")) {
                    val colonIdx = addr.lastIndexOf(':')
                    if (colonIdx in 0 until addr.length - 1) {
                        val portStr = addr.substring(colonIdx + 1)
                        val port = portStr.toIntOrNull()
                        if (port != null && port in 1..65535) {
                            return port
                        }
                    }
                }
            }
            return defaultPort
        }
    }

    private val running = AtomicBoolean(false)
    private val discoveredPeers = ConcurrentHashMap<String, String>()

    @Volatile
    private var listenerSocket: DatagramSocket? = null
    private var listenerThread: Thread? = null
    private var senderThread: Thread? = null

    fun getDiscoveredPeers(): Map<String, String> = HashMap(discoveredPeers)

    @Synchronized
    fun start(localDeviceId: String, tcpListenPort: Int) {
        if (localDeviceId.isBlank() || tcpListenPort !in 1..65535) {
            Log.w(TAG, "Cannot start: invalid deviceId or port=$tcpListenPort")
            return
        }
        if (!running.compareAndSet(false, true)) {
            return
        }

        Log.i(TAG, "Starting hotspot UDP discovery on port $DISCOVERY_PORT (tcpPort=$tcpListenPort)")

        listenerThread = Thread({ runListener(localDeviceId, tcpListenPort) }, "HotspotDiscovery-Recv").apply {
            isDaemon = true
            start()
        }
        senderThread = Thread({ runSender(localDeviceId, tcpListenPort) }, "HotspotDiscovery-Send").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        if (!running.compareAndSet(true, false)) {
            return
        }
        Log.i(TAG, "Stopping hotspot UDP discovery")
        try {
            listenerSocket?.close()
        } catch (_: Exception) {
        }
        listenerSocket = null
        listenerThread?.interrupt()
        senderThread?.interrupt()
        listenerThread = null
        senderThread = null
        discoveredPeers.clear()
    }

    private fun runListener(localDeviceId: String, tcpListenPort: Int) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = SOCKET_TIMEOUT_MS
                bind(InetSocketAddress(DISCOVERY_PORT))
            }
            listenerSocket = socket

            val buffer = ByteArray(1024)
            while (running.get()) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                handleIncomingPacket(socket, packet, localDeviceId, tcpListenPort)
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Listener stopped unexpectedly", e)
            }
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            if (listenerSocket === socket) {
                listenerSocket = null
            }
        }
    }

    private fun handleIncomingPacket(
        socket: DatagramSocket,
        packet: DatagramPacket,
        localDeviceId: String,
        tcpListenPort: Int
    ) {
        val raw = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8).trim()
        if (!raw.startsWith(PROTOCOL_PREFIX)) return

        val parts = raw.removePrefix(PROTOCOL_PREFIX).split('|')
        if (parts.size < 3) return

        val peerId = parts[0].trim()
        val peerPort = parts[1].trim().toIntOrNull() ?: return
        val isReply = parts[2].trim() == "1"

        if (peerId == localDeviceId) return
        if (!DEVICE_ID_REGEX.matches(peerId)) return
        if (peerPort !in 1..65535) return

        val sourceAddr = packet.address ?: return
        if (sourceAddr.isLoopbackAddress) return

        val directAddress = formatSyncthingAddress(sourceAddr, peerPort) ?: return
        val previous = discoveredPeers.put(peerId, directAddress)
        if (previous != directAddress) {
            Log.i(TAG, "Discovered peer $peerId at $directAddress (reply=$isReply)")
            val intent = Intent(ACTION_PEER_DISCOVERED).apply {
                putExtra(EXTRA_DEVICE_ID, peerId)
                putExtra(EXTRA_DIRECT_ADDRESS, directAddress)
            }
            LocalBroadcastManager.getInstance(context).sendBroadcast(intent)
        }

        if (!isReply) {
            sendUnicastReply(socket, sourceAddr, packet.port, localDeviceId, tcpListenPort)
        }
    }

    private fun sendUnicastReply(
        socket: DatagramSocket,
        targetAddr: InetAddress,
        sourcePort: Int,
        localDeviceId: String,
        tcpListenPort: Int
    ) {
        val payload = "${PROTOCOL_PREFIX}${localDeviceId}|${tcpListenPort}|1".toByteArray(StandardCharsets.UTF_8)
        try {
            socket.send(DatagramPacket(payload, payload.size, targetAddr, DISCOVERY_PORT))
            if (sourcePort != DISCOVERY_PORT && sourcePort in 1..65535) {
                socket.send(DatagramPacket(payload, payload.size, targetAddr, sourcePort))
            }
        } catch (e: Exception) {
            Log.d(TAG, "Failed to send unicast reply to ${targetAddr.hostAddress}", e)
        }
    }

    private fun runSender(localDeviceId: String, tcpListenPort: Int) {
        val payload = "${PROTOCOL_PREFIX}${localDeviceId}|${tcpListenPort}|0".toByteArray(StandardCharsets.UTF_8)
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
            }
            while (running.get()) {
                val targets = collectTargetAddresses()
                for (target in targets) {
                    if (!running.get()) break
                    try {
                        socket.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
                    } catch (e: Exception) {
                        Log.d(TAG, "Probe send failed to ${target.hostAddress}: ${e.message}")
                    }
                }
                try {
                    Thread.sleep(ANNOUNCE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "Sender stopped unexpectedly", e)
            }
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun collectTargetAddresses(): Set<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()

        // 1. Active network default gateway (on a hotspot client, this is the phone hosting the AP).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNetwork = cm?.activeNetwork
                val linkProps = if (activeNetwork != null) cm.getLinkProperties(activeNetwork) else null
                linkProps?.routes?.forEach { route ->
                    val gw = route.gateway
                    if (route.isDefaultRoute && gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                        targets.add(gw)
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 2. Fallback via legacy WifiManager DHCP info (covers API < 23 and offline hotspots
        // where activeNetwork may be cellular or absent).
        try {
            @Suppress("DEPRECATION")
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val gwInt = wifi?.dhcpInfo?.gateway ?: 0
            if (gwInt != 0) {
                val bytes = byteArrayOf(
                    (gwInt and 0xff).toByte(),
                    ((gwInt shr 8) and 0xff).toByte(),
                    ((gwInt shr 16) and 0xff).toByte(),
                    ((gwInt shr 24) and 0xff).toByte()
                )
                val gwAddr = InetAddress.getByAddress(bytes)
                if (!gwAddr.isAnyLocalAddress && !gwAddr.isLoopbackAddress) {
                    targets.add(gwAddr)
                }
            }
        } catch (_: Exception) {
        }

        // 3. Per-interface IPv4 subnet broadcasts (covers SoftAP and standard Wi-Fi LANs).
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val intf = interfaces.nextElement()
                if (!intf.isUp || intf.isLoopback) continue
                for (ifAddr in intf.interfaceAddresses) {
                    val addr = ifAddr.address
                    val bcast = ifAddr.broadcast
                    if (addr is Inet4Address && addr.isSiteLocalAddress && bcast != null) {
                        targets.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 4. General IPv4 broadcast fallback.
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }

        return targets
    }

    private fun formatSyncthingAddress(addr: InetAddress, port: Int): String? {
        return when (addr) {
            is Inet4Address -> "tcp4://${addr.hostAddress}:$port"
            is Inet6Address -> {
                val host = addr.hostAddress?.substringBefore('%') ?: return null
                "tcp6://[$host]:$port"
            }
            else -> null
        }
    }
}
