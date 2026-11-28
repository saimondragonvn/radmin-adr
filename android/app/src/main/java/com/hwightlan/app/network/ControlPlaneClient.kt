package com.hwightlan.app.network

import com.hwightlan.app.model.LanWorldInfo
import com.hwightlan.app.model.PeerInfo
import com.hwightlan.app.model.TransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

data class RoomJoinResult(
    val isHost: Boolean,
    val peerId: Int,
    val virtualIp: String,
    val subnetMask: Int,
    val sessionKey: String,
    val udpPort: Int,
    val roomCode: String,
    val roomName: String,
    val peers: List<PeerInfo>,
    val lanWorld: LanWorldInfo?
)

interface ControlPlaneListener {
    fun onConnected()
    fun onRoomJoined(result: RoomJoinResult)
    fun onPeersUpdated(peers: List<PeerInfo>, lanWorld: LanWorldInfo?)
    fun onLanWorldUpdated(lanWorld: LanWorldInfo?)
    fun onBinaryRelayFrame(data: ByteArray)
    fun onPunchNow(fromPeerId: Int)
    fun onServerError(code: String, message: String)
    fun onReconnecting(attempt: Int, reason: String)
    fun onDisconnected(reason: String)
}

/**
 * WebSocket signaling client with exponential-backoff Auto-Reconnect and 15s Heartbeat.
 */
class ControlPlaneClient(
    private val scope: CoroutineScope,
    private val listener: ControlPlaneListener
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    private val intentionallyClosed = AtomicBoolean(false)
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null

    private var serverUrl: String = ""
    private var initialCommandJson: String = ""
    private var reconnectAttempt = 0
    private var myPeerId: Int = 0
    private var activeRoomCode: String = ""
    private var activePassword: String = ""
    private var activePlayerName: String = ""
    private var hasJoinedOnce = false

    fun connectAndCreateRoom(
        wsUrl: String,
        roomName: String,
        password: String,
        playerName: String,
        localIp: String,
        localUdpPort: Int
    ) {
        serverUrl = normalizeWsUrl(wsUrl)
        activePassword = password
        activePlayerName = playerName
        hasJoinedOnce = false
        initialCommandJson = JSONObject().apply {
            put("type", "create_room")
            put("roomName", roomName)
            put("password", password)
            put("playerName", playerName)
            put("localIp", localIp)
            put("localUdpPort", localUdpPort)
        }.toString()
        startConnection()
    }

    fun connectAndJoinRoom(
        wsUrl: String,
        roomCode: String,
        password: String,
        playerName: String,
        localIp: String,
        localUdpPort: Int
    ) {
        serverUrl = normalizeWsUrl(wsUrl)
        activeRoomCode = roomCode.trim().uppercase()
        activePassword = password
        activePlayerName = playerName
        hasJoinedOnce = false
        initialCommandJson = JSONObject().apply {
            put("type", "join_room")
            put("roomCode", activeRoomCode)
            put("password", password)
            put("playerName", playerName)
            put("localIp", localIp)
            put("localUdpPort", localUdpPort)
        }.toString()
        startConnection()
    }

    fun announceLanWorld(port: Int, motd: String) {
        val payload = JSONObject().apply {
            put("type", "lan_announce")
            put("port", port)
            put("motd", motd)
        }.toString()
        webSocket?.send(payload)
    }

    /**
     * Publishes STUN-discovered IPv4 AND Global IPv6 NAT endpoints over WebSocket so peers
     * across different Wi-Fi / 4G / 5G networks can perform direct Dual-Stack UDP Hole Punching.
     */
    fun publishStunEndpoint(
        publicIp: String,
        publicPort: Int,
        publicIpv6: String,
        publicIpv6Port: Int,
        localIp: String,
        localUdpPort: Int
    ) {
        val payload = JSONObject().apply {
            put("type", "update_endpoint")
            put("publicIp", publicIp)
            put("publicPort", publicPort)
            put("publicIpv6", publicIpv6)
            put("publicIpv6Port", publicIpv6Port)
            put("localIp", localIp)
            put("localUdpPort", localUdpPort)
        }.toString()
        webSocket?.send(payload)
    }

    /**
     * Asks the coordination server to trigger a synchronized punch burst on remote peers.
     */
    fun sendPunchSync() {
        webSocket?.send(JSONObject().put("type", "punch_sync").toString())
    }

    /**
     * Tier-3 universal fallback: relays an encrypted 12-byte WireProtocol frame over
     * WebSocket Binary (port 443) when both P2P UDP and Server UDP Relay are blocked.
     */
    fun sendBinaryFrame(frameBytes: ByteArray): Boolean {
        return webSocket?.send(frameBytes.toByteString()) ?: false
    }

    fun triggerImmediateReconnect() {
        if (intentionallyClosed.get() || serverUrl.isBlank()) return
        try {
            webSocket?.cancel()
        } catch (_: Exception) {
        }
        scheduleReconnect("Mạng điện thoại vừa thay đổi")
    }

    /**
     * Hot-swaps the WebSocket target to an auto-discovered live Server immediately.
     */
    fun switchServerUrl(newWsUrl: String) {
        if (intentionallyClosed.get() || newWsUrl.isBlank()) return
        val normalized = normalizeWsUrl(newWsUrl)
        if (normalized == serverUrl) return
        serverUrl = normalized
        reconnectAttempt = 0
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        try {
            webSocket?.cancel()
        } catch (_: Exception) {
        }
        startConnection()
    }

    fun disconnect() {
        intentionallyClosed.set(true)
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        try {
            webSocket?.send(JSONObject().put("type", "leave_room").toString())
            webSocket?.close(1000, "User disconnected")
        } catch (_: Exception) {
        }
        webSocket = null
        httpClient.dispatcher.executorService.shutdown()
    }

    private fun startConnection() {
        intentionallyClosed.set(false)
        reconnectJob?.cancel()

        val request = try {
            Request.Builder().url(serverUrl).build()
        } catch (e: Exception) {
            listener.onServerError("BAD_URL", "Địa chỉ Server không hợp lệ: ${e.message}")
            return
        }

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                reconnectAttempt = 0
                listener.onConnected()
                // On reconnect after having joined a room, rejoin the same room code
                val cmd = if (hasJoinedOnce && activeRoomCode.isNotEmpty()) {
                    JSONObject().apply {
                        put("type", "join_room")
                        put("roomCode", activeRoomCode)
                        put("password", activePassword)
                        put("playerName", activePlayerName)
                    }.toString()
                } else {
                    initialCommandJson
                }
                ws.send(cmd)
                startHeartbeatLoop(ws)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleJsonMessage(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                listener.onBinaryRelayFrame(bytes.toByteArray())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                heartbeatJob?.cancel()
                if (!intentionallyClosed.get()) {
                    scheduleReconnect(reason.ifBlank { "Kết nối bị đóng ($code)" })
                } else {
                    listener.onDisconnected("Đã ngắt kết nối")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                heartbeatJob?.cancel()
                if (!intentionallyClosed.get()) {
                    scheduleReconnect(t.message ?: "Mất kết nối tới Server điều phối")
                }
            }
        })
    }

    private fun startHeartbeatLoop(ws: WebSocket) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && !intentionallyClosed.get()) {
                delay(15_000L)
                val hb = JSONObject()
                    .put("type", "heartbeat")
                    .put("ts", System.currentTimeMillis())
                    .toString()
                if (!ws.send(hb)) break
            }
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (intentionallyClosed.get()) return
        if (reconnectJob?.isActive == true) return
        reconnectAttempt += 1
        val delayMs = min(15_000L, 1_500L * (1L shl min(reconnectAttempt - 1, 3)))
        listener.onReconnecting(reconnectAttempt, "$reason (thử lại sau ${delayMs / 1000}s)")
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!intentionallyClosed.get()) {
                startConnection()
            }
        }
    }

    private fun handleJsonMessage(raw: String) {
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }

        when (json.optString("type")) {
            "room_joined" -> {
                val room = json.optJSONObject("room") ?: return
                myPeerId = json.optInt("peerId")
                activeRoomCode = room.optString("roomCode")
                hasJoinedOnce = true
                val peers = parsePeers(room.optJSONArray("peers"), myPeerId)
                val lanWorld = parseLanWorld(room.optJSONObject("lanWorld"))

                listener.onRoomJoined(
                    RoomJoinResult(
                        isHost = json.optBoolean("isHost"),
                        peerId = myPeerId,
                        virtualIp = json.optString("virtualIp"),
                        subnetMask = json.optInt("subnetMask", 24),
                        sessionKey = json.optString("sessionKey"),
                        udpPort = json.optInt("udpPort", 41820),
                        roomCode = activeRoomCode,
                        roomName = room.optString("roomName"),
                        peers = peers,
                        lanWorld = lanWorld
                    )
                )
            }

            "peer_joined", "peer_left" -> {
                val room = json.optJSONObject("room") ?: return
                val peers = parsePeers(room.optJSONArray("peers"), myPeerId)
                val lanWorld = parseLanWorld(room.optJSONObject("lanWorld"))
                listener.onPeersUpdated(peers, lanWorld)
            }

            "peer_endpoints" -> {
                val peers = parsePeers(json.optJSONArray("peers"), myPeerId)
                listener.onPeersUpdated(peers, null)
            }

            "lan_world_updated" -> {
                listener.onLanWorldUpdated(parseLanWorld(json.optJSONObject("lanWorld")))
            }

            "punch_now" -> {
                listener.onPunchNow(json.optInt("fromPeerId", -1))
            }

            "error" -> {
                val code = json.optString("code", "SERVER_ERROR")
                val message = json.optString("message", "Lỗi từ Server điều phối")
                if (code == "ROOM_NOT_FOUND" || code == "INVALID_PASSWORD" || code == "ROOM_FULL") {
                    intentionallyClosed.set(true)
                }
                listener.onServerError(code, message)
            }
        }
    }

    private fun parsePeers(arr: JSONArray?, selfPeerId: Int): List<PeerInfo> {
        if (arr == null) return emptyList()
        val list = ArrayList<PeerInfo>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val pid = obj.optInt("peerId")
            list.add(
                PeerInfo(
                    peerId = pid,
                    playerName = obj.optString("playerName", "Player-$pid"),
                    virtualIp = obj.optString("virtualIp", "10.66.0.$pid"),
                    isHost = obj.optBoolean("isHost"),
                    publicIp = obj.optString("publicIp", ""),
                    publicPort = obj.optInt("publicPort", 0),
                    publicIpv6 = obj.optString("publicIpv6", ""),
                    publicIpv6Port = obj.optInt("publicIpv6Port", 0),
                    localIp = obj.optString("localIp", ""),
                    localUdpPort = obj.optInt("localUdpPort", 0),
                    transportMode = if (pid == selfPeerId) TransportMode.DIRECT else TransportMode.CONNECTING,
                    isSelf = pid == selfPeerId
                )
            )
        }
        return list
    }

    private fun parseLanWorld(obj: JSONObject?): LanWorldInfo? {
        if (obj == null) return null
        val port = obj.optInt("port", 0)
        if (port !in 1..65535) return null
        return LanWorldInfo(
            hostPeerId = obj.optInt("hostPeerId", 1),
            hostIp = obj.optString("hostIp", "10.66.0.1"),
            port = port,
            motd = obj.optString("motd", "Minecraft LAN World"),
            updatedAtMs = obj.optLong("updatedAt", System.currentTimeMillis())
        )
    }

    companion object {
        fun normalizeWsUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.startsWith("ws://") || trimmed.startsWith("wss://")) {
                return if (trimmed.endsWith("/ws")) trimmed else "${trimmed.trimEnd('/')}/ws"
            }
            if (trimmed.startsWith("https://")) {
                val hostPath = trimmed.removePrefix("https://").trimEnd('/')
                return if (hostPath.endsWith("/ws")) "wss://$hostPath" else "wss://$hostPath/ws"
            }
            if (trimmed.startsWith("http://")) {
                val hostPath = trimmed.removePrefix("http://").trimEnd('/')
                return if (hostPath.endsWith("/ws")) "ws://$hostPath" else "ws://$hostPath/ws"
            }
            val cleaned = trimmed.trimEnd('/')
            val hostOnly = cleaned.substringBefore("/").substringBefore(":")
            val isIpOrLocal = hostOnly.all { it.isDigit() || it == '.' } || hostOnly == "localhost"
            val scheme = if (isIpOrLocal) "ws://" else "wss://"
            return if (cleaned.endsWith("/ws")) "$scheme$cleaned" else "$scheme$cleaned/ws"
        }

        fun extractHostFromWsUrl(wsUrl: String): String {
            val normalized = normalizeWsUrl(wsUrl)
            val withoutScheme = normalized.removePrefix("ws://").removePrefix("wss://")
            val authority = withoutScheme.substringBefore("/")
            return authority.substringBefore(":")
        }
    }
}
