package com.hwightlan.app.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    ERROR
}

enum class TransportMode(val label: String) {
    DIRECT("P2P Trực tiếp"),
    DIRECT_V6("P2P IPv6"),
    DIRECT_V4("P2P IPv4"),
    RELAY("UDP Relay"),
    RELAY_WSS("WSS Relay 443"),
    CONNECTING("Đang kết nối...")
}

enum class LogLevel {
    INFO,
    P2P,
    WARN,
    ERROR
}

data class PeerInfo(
    val peerId: Int,
    val playerName: String,
    val virtualIp: String,
    val isHost: Boolean,
    val publicIp: String = "",
    val publicPort: Int = 0,
    val publicIpv6: String = "",
    val publicIpv6Port: Int = 0,
    val localIp: String = "",
    val localUdpPort: Int = 0,
    val pingMs: Int? = null,
    val jitterMs: Int? = null,
    val transportMode: TransportMode = TransportMode.CONNECTING,
    val isSelf: Boolean = false
)

data class LanWorldInfo(
    val hostPeerId: Int,
    val hostIp: String,
    val port: Int,
    val motd: String,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val directAddress: String get() = "$hostIp:$port"
}

data class LogEntry(
    val timestamp: String,
    val level: LogLevel,
    val message: String
)

data class VpnUiState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val isHost: Boolean = false,
    val roomCode: String = "",
    val roomName: String = "",
    val serverUrl: String = "wss://hwightlan-server.giahoai.workers.dev/ws",
    val udpPort: Int = 41820,
    val myPeerId: Int = 0,
    val myVirtualIp: String = "",
    val myPublicEndpoint: String = "",
    val playerName: String = "Player",
    val peers: List<PeerInfo> = emptyList(),
    val lanWorld: LanWorldInfo? = null,
    val manualLanPort: String = "",
    val errorMessage: String? = null,
    val gamingTurboEnabled: Boolean = true,
    val txPackets: Long = 0,
    val rxPackets: Long = 0,
    val logs: List<LogEntry> = emptyList()
) {
    val averagePingMs: Int?
        get() {
            val pings = peers.filter { !it.isSelf }.mapNotNull { it.pingMs }
            return if (pings.isEmpty()) null else pings.average().toInt()
        }
}

/**
 * Thread-safe reactive repository bridging HwightVpnService and Jetpack Compose UI.
 */
object VpnSessionRepository {
    private const val MAX_LOGS = 120
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    private val _state = MutableStateFlow(VpnUiState())
    val state: StateFlow<VpnUiState> = _state.asStateFlow()

    fun update(transform: (VpnUiState) -> VpnUiState) {
        _state.update(transform)
    }

    fun appendLog(level: LogLevel, message: String) {
        val ts = timeFormat.get()?.format(Date()) ?: "--:--:--"
        val entry = LogEntry(timestamp = ts, level = level, message = message)
        _state.update { current ->
            val updated = (current.logs + entry).takeLast(MAX_LOGS)
            current.copy(logs = updated)
        }
    }

    fun clearError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun resetDisconnected(error: String? = null) {
        _state.update { current ->
            current.copy(
                connectionState = if (error != null) ConnectionState.ERROR else ConnectionState.DISCONNECTED,
                isHost = false,
                roomCode = "",
                roomName = "",
                myPeerId = 0,
                myVirtualIp = "",
                myPublicEndpoint = "",
                peers = emptyList(),
                lanWorld = null,
                errorMessage = error,
                txPackets = 0,
                rxPackets = 0
            )
        }
    }
}
