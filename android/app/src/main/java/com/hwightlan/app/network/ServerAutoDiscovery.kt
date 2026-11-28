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
 * Zero-Config Multi-Network Server Auto-Discovery & Auto-Failover Engine.
 *
 * Works seamlessly across:
 *  - Branch 1 (Public Internet — Neighbor Wi-Fi / 4G / 5G): Probes saved Public WSS/VPS server
 *    AND built-in Public Cloud Relay (wss:// port 443).
 *  - Branch 2 (Local Wi-Fi LAN): Broadcasts UDP DISCOVER (0x0A) on port 41820 for ultra-low
 *    latency local server discovery when playing on the same Wi-Fi as the host PC.
 */
object ServerAutoDiscovery {

    const val DEFAULT_PUBLIC_WS_URL = "wss://hwightlan-server.giahoai.workers.dev/ws"

    private val probeClient = OkHttpClient.Builder()
        .connectTimeout(5000, TimeUnit.MILLISECONDS)
        .readTimeout(5000, TimeUnit.MILLISECONDS)
        .build()

    suspend fun resolveBestServer(
        context: Context,
        savedWsUrl: String,
        savedUdpPort: Int
    ): AutoDiscoveryResult = coroutineScope {
        val rawNormalized = if (savedWsUrl.isNotBlank()) ControlPlaneClient.normalizeWsUrl(savedWsUrl) else ""
        val isDeprecatedTunnel = rawNormalized.contains("trycloudflare.com", ignoreCase = true)
        val normalizedSaved = if (isDeprecatedTunnel) "" else rawNormalized

        val lanDeferred = async(Dispatchers.IO) {
            discoverLanServers(context, udpPort = savedUdpPort.takeIf { it in 1..65535 } ?: 41820)
        }
        val savedDeferred = async(Dispatchers.IO) {
            if (normalizedSaved.isNotBlank()) probeHttpHealth(normalizedSaved, savedUdpPort) else null
        }
        val publicDeferred = async(Dispatchers.IO) {
            if (DEFAULT_PUBLIC_WS_URL.isNotBlank() && DEFAULT_PUBLIC_WS_URL != normalizedSaved) {
                probeHttpHealth(DEFAULT_PUBLIC_WS_URL, 41820, overrideLabel = "Cloudflare Edge (24/7)")
            } else {
                null
            }
        }

        val lanServers = lanDeferred.await()
        val healthySaved = savedDeferred.await()
        val healthyPublic = publicDeferred.await()

        val merged = LinkedHashMap<String, DiscoveredServer>()
        if (healthyPublic != null) merged[healthyPublic.wsUrl] = healthyPublic
        if (healthySaved != null && !merged.containsKey(healthySaved.wsUrl)) {
            merged[healthySaved.wsUrl] = healthySaved
        }
        for (srv in lanServers) {
            if (!merged.containsKey(srv.wsUrl)) merged[srv.wsUrl] = srv
        }
        val candidates = merged.values.sortedBy { it.latencyMs }

        val savedIsPrivateLan = isPrivateIpv4Host(ControlPlaneClient.extractHostFromWsUrl(normalizedSaved))

        // Selection priority for guaranteed Cross-Network Co-op (Home Wi-Fi <-> Neighbor Wi-Fi / 4G / 5G):
        // 1) If user has a healthy custom Public VPS/Cloudflare URL saved -> keep it!
        // 2) Permanent Cloudflare Edge (hwightlan-server.giahoai.workers.dev) -> ALWAYS preferred so
        //    Home Wi-Fi and Neighbor Wi-Fi / 4G players ALWAYS meet on the exact same server!
        // 3) Local LAN PC server -> offline/fallback option when Internet is unavailable!
        val chosen = when {
            healthySaved != null && !savedIsPrivateLan -> healthySaved
            healthyPublic != null -> healthyPublic
            lanServers.isNotEmpty() -> lanServers.first()
            healthySaved != null -> healthySaved
            else -> null
        }

        val switched = chosen != null && chosen.wsUrl != rawNormalized
        val status = when {
            chosen != null && switched ->
                "Tự động kết nối ${chosen.sourceLabel}: ${chosen.hostIp} (${chosen.latencyMs}ms)"
            chosen != null ->
                "Sẵn sàng (${chosen.sourceLabel}): ${chosen.hostIp} (${chosen.latencyMs}ms)"
            else ->
                "Không liên lạc được Server — kiểm tra kết nối Internet (Wi-Fi/4G)"
        }

        AutoDiscoveryResult(
            selected = chosen,
            candidates = candidates,
            statusMessage = status,
            switchedAutomatically = switched
        )
    }

    suspend fun discoverLanServers(
        context: Context,
        udpPort: Int = 41820,
        timeoutMs: Long = 1000L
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
                soTimeout = 220
            }

            val startNs = System.nanoTime()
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
                if (!sentSecondBurst && elapsedMs >= 180L && discovered.isEmpty()) {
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

    fun probeHttpHealth(
        wsUrl: String,
        fallbackUdpPort: Int,
        overrideLabel: String? = null
    ): DiscoveredServer? {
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
                val label = overrideLabel ?: if (isPrivateIpv4Host(host)) "LAN đã lưu" else "Cloud Public (4G/Wi-Fi khác)"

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
