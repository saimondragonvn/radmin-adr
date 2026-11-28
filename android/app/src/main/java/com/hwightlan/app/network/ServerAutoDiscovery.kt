package com.hwightlan.app.network

import android.content.Context
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

data class DiscoveredServer(
    val wsUrl: String,
    val hostIp: String,
    val httpPort: Int,
    val udpPort: Int,
    val latencyMs: Int,
    val sourceLabel: String,
    val activeRooms: Int = 0
)

data class AutoDiscoveryResult(
    val selected: DiscoveredServer?,
    val candidates: List<DiscoveredServer>,
    val statusMessage: String,
    val switchedAutomatically: Boolean
)

/**
 * Zero-Config Server Auto-Discovery & Health-Check Engine.
 *
 * Branch 1 (LAN Wi-Fi): Broadcasts WireProtocol.TYPE_DISCOVER (0x0A) to 255.255.255.255
 *   AND every active IPv4 subnet directed broadcast (e.g. 192.168.1.255) on UDP 41820.
 *   Resolves the exact live Server IP directly from DISCOVER_ACK source address.
 *
 * Branch 2 (Saved / Public VPS): Concurrently checks HTTP GET /health on the saved server URL
 *   so 4G/5G players connecting to a remote VPS stay connected seamlessly.
 */
object ServerAutoDiscovery {

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(1800, TimeUnit.MILLISECONDS)
        .readTimeout(1800, TimeUnit.MILLISECONDS)
        .build()

    suspend fun resolveBestServer(
        context: Context,
        savedWsUrl: String,
        savedUdpPort: Int
    ): AutoDiscoveryResult = coroutineScope {
        val lanDeferred = async(Dispatchers.IO) {
            discoverLanServers(context, udpPort = savedUdpPort.takeIf { it in 1..65535 } ?: 41820)
        }
        val savedDeferred = async(Dispatchers.IO) {
            if (savedWsUrl.isNotBlank()) probeHttpHealth(savedWsUrl, savedUdpPort) else null
        }

        val lanServers = lanDeferred.await()
        val healthySaved = savedDeferred.await()

        val merged = LinkedHashMap<String, DiscoveredServer>()
        for (srv in lanServers) {
            merged[srv.wsUrl] = srv
        }
        if (healthySaved != null && !merged.containsKey(healthySaved.wsUrl)) {
            merged[healthySaved.wsUrl] = healthySaved
        }
        val candidates = merged.values.sortedBy { it.latencyMs }

        val normalizedSaved = if (savedWsUrl.isNotBlank()) ControlPlaneClient.normalizeWsUrl(savedWsUrl) else ""
        val savedIsPrivateLan = isPrivateIpv4Host(ControlPlaneClient.extractHostFromWsUrl(normalizedSaved))

        // Auto-switch priority:
        // 1) If saved server is offline -> auto-switch to fastest discovered LAN server!
        // 2) If saved server is a stale private LAN IP & a faster/live LAN server was found -> auto-switch!
        // 3) If saved server is a healthy Public VPS (4G/5G mode) -> keep it active!
        val chosen = when {
            healthySaved == null && lanServers.isNotEmpty() -> lanServers.first()
            savedIsPrivateLan && lanServers.isNotEmpty() -> lanServers.first()
            healthySaved != null -> healthySaved
            lanServers.isNotEmpty() -> lanServers.first()
            else -> null
        }

        val switched = chosen != null && chosen.wsUrl != normalizedSaved
        val status = when {
            chosen != null && switched ->
                "Tự động đổi sang ${chosen.hostIp}:${chosen.httpPort} (${chosen.sourceLabel} • ${chosen.latencyMs}ms)"
            chosen != null ->
                "Server sẵn sàng: ${chosen.hostIp}:${chosen.httpPort} (${chosen.sourceLabel} • ${chosen.latencyMs}ms)"
            else ->
                "Chưa thấy Server trong Wi-Fi — bật Server trên PC cùng Wi-Fi hoặc nhập IP VPS Public (4G/5G)"
        }

        AutoDiscoveryResult(
            selected = chosen,
            candidates = candidates,
            statusMessage = status,
            switchedAutomatically = switched
        )
    }

    /**
     * Broadcasts UDP DISCOVER (0x0A) across the local Wi-Fi subnet and collects DISCOVER_ACK (0x0B).
     */
    suspend fun discoverLanServers(
        context: Context,
        udpPort: Int = 41820,
        timeoutMs: Long = 1200L
    ): List<DiscoveredServer> = withContext(Dispatchers.IO) {
        val discovered = LinkedHashMap<String, DiscoveredServer>()
        var multicastLock: WifiManager.MulticastLock? = null
        var socket: DatagramSocket? = null

        try {
            val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiMgr?.createMulticastLock("HwightLAN-AutoDiscover")?.apply {
                setReferenceCounted(false)
                acquire()
            }

            val targets = collectBroadcastTargets()
            val discoverFrame = WireProtocol.encode(
                type = WireProtocol.TYPE_DISCOVER,
                roomHash = 0,
                srcPeerId = 0,
                dstPeerId = WireProtocol.SERVER_PEER_ID
            )

            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 250
            }

            val startNs = System.nanoTime()
            // Burst 1
            for (addr in targets) {
                try {
                    socket.send(DatagramPacket(discoverFrame, discoverFrame.size, addr, udpPort))
                } catch (_: Exception) {
                }
            }

            val recvBuf = ByteArray(1024)
            val recvPkt = DatagramPacket(recvBuf, recvBuf.size)
            var sentSecondBurst = false
            val deadlineMs = System.currentTimeMillis() + timeoutMs

            while (System.currentTimeMillis() < deadlineMs) {
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                if (!sentSecondBurst && elapsedMs >= 200L && discovered.isEmpty()) {
                    sentSecondBurst = true
                    for (addr in targets) {
                        try {
                            socket.send(DatagramPacket(discoverFrame, discoverFrame.size, addr, udpPort))
                        } catch (_: Exception) {
                        }
                    }
                }

                try {
                    socket.receive(recvPkt)
                    val frame = WireProtocol.decode(recvPkt.data, recvPkt.length) ?: continue
                    if (frame.type != WireProtocol.TYPE_DISCOVER_ACK) continue

                    val serverIp = recvPkt.address?.hostAddress?.takeIf { it.isNotBlank() } ?: continue
                    val json = JSONObject(frame.payload.toString(Charsets.UTF_8))
                    if (json.optString("service") != "HwightLAN") continue

                    val httpPort = json.optInt("httpPort", 8080)
                    val respUdpPort = json.optInt("udpPort", udpPort)
                    val wsPath = json.optString("wsPath", "/ws").ifBlank { "/ws" }
                    val activeRooms = json.optInt("activeRooms", 0)
                    val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceIn(1, 9999)
                    val wsUrl = "ws://$serverIp:$httpPort$wsPath"

                    if (!discovered.containsKey(wsUrl)) {
                        discovered[wsUrl] = DiscoveredServer(
                            wsUrl = wsUrl,
                            hostIp = serverIp,
                            httpPort = httpPort,
                            udpPort = respUdpPort,
                            latencyMs = rttMs,
                            sourceLabel = "LAN Wi-Fi",
                            activeRooms = activeRooms
                        )
                    }
                } catch (_: SocketTimeoutException) {
                    if (discovered.isNotEmpty()) break
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
            try {
                if (multicastLock?.isHeld == true) multicastLock.release()
            } catch (_: Exception) {
            }
        }

        discovered.values.sortedBy { it.latencyMs }
    }

    /**
     * Checks GET /health on a configured ws:// or wss:// URL to confirm liveness & RTT.
     */
    fun probeHttpHealth(wsUrl: String, fallbackUdpPort: Int): DiscoveredServer? {
        return try {
            val normalizedWs = ControlPlaneClient.normalizeWsUrl(wsUrl)
            val healthUrl = buildHealthUrl(normalizedWs)
            val startNs = System.nanoTime()
            val req = Request.Builder().url(healthUrl).get().build()
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                if (json.optString("status") != "ok") return null

                val rttMs = ((System.nanoTime() - startNs) / 1_000_000L).toInt().coerceIn(1, 9999)
                val host = ControlPlaneClient.extractHostFromWsUrl(normalizedWs)
                val httpPort = extractPortFromWsUrl(normalizedWs)
                val udpPort = json.optInt("udpPort", fallbackUdpPort)
                val label = if (isPrivateIpv4Host(host)) "LAN đã lưu" else "VPS Public"

                DiscoveredServer(
                    wsUrl = normalizedWs,
                    hostIp = host,
                    httpPort = httpPort,
                    udpPort = udpPort,
                    latencyMs = rttMs,
                    sourceLabel = label,
                    activeRooms = json.optInt("activeRooms", 0)
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun buildHealthUrl(wsUrl: String): String {
        val normalized = ControlPlaneClient.normalizeWsUrl(wsUrl)
        val httpBase = when {
            normalized.startsWith("wss://") -> "https://" + normalized.removePrefix("wss://")
            normalized.startsWith("ws://") -> "http://" + normalized.removePrefix("ws://")
            else -> "http://$normalized"
        }
        return httpBase.removeSuffix("/ws").trimEnd('/') + "/health"
    }

    fun extractPortFromWsUrl(wsUrl: String): Int {
        val normalized = ControlPlaneClient.normalizeWsUrl(wsUrl)
        val isSecure = normalized.startsWith("wss://")
        val authority = normalized.removePrefix("ws://").removePrefix("wss://").substringBefore("/")
        val portPart = authority.substringAfter(":", "")
        return portPart.toIntOrNull() ?: if (isSecure) 443 else 80
    }

    fun isPrivateIpv4Host(host: String): Boolean {
        return host.startsWith("192.168.") ||
            host.startsWith("10.") ||
            host.startsWith("172.16.") ||
            host.startsWith("172.17.") ||
            host.startsWith("172.18.") ||
            host.startsWith("172.19.") ||
            host.startsWith("172.2") ||
            host.startsWith("172.30.") ||
            host.startsWith("172.31.") ||
            host == "localhost" ||
            host == "127.0.0.1"
    }

    private fun collectBroadcastTargets(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.name.startsWith("tun")) continue
                for (ifAddr in nif.interfaceAddresses) {
                    val addr = ifAddr.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        ifAddr.broadcast?.let { result.add(it) }
                    }
                }
            }
        } catch (_: Exception) {
        }
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {
        }
        return result.toList()
    }
}
