package com.hwightlan.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.hwightlan.app.MainActivity
import com.hwightlan.app.R
import com.hwightlan.app.model.ConnectionState
import com.hwightlan.app.model.LanWorldInfo
import com.hwightlan.app.model.LogLevel
import com.hwightlan.app.model.PeerInfo
import com.hwightlan.app.model.VpnSessionRepository
import com.hwightlan.app.network.ControlPlaneClient
import com.hwightlan.app.network.ControlPlaneListener
import com.hwightlan.app.network.HostLanMulticastSniffer
import com.hwightlan.app.network.RoomJoinResult
import com.hwightlan.app.network.ServerAutoDiscovery
import com.hwightlan.app.network.TunnelEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * Anti-Kill Foreground VpnService with Split Tunneling (10.66.0.0/24 + 224.0.2.60/32),
 * NetworkCallback handover (Wi-Fi <-> 4G/5G), persistent gaming notification,
 * and deterministic ParcelFileDescriptor / socket cleanup.
 */
class HwightVpnService : VpnService(), ControlPlaneListener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var controlClient: ControlPlaneClient? = null
    private var tunInterface: ParcelFileDescriptor? = null
    private var tunnelEngine: TunnelEngine? = null
    private var hostLanSniffer: HostLanMulticastSniffer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLowLatencyLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private var serverWsUrl: String = ""
    private var udpPortOverride: Int = 0
    private var lastDetectedLanPort: Int = 0
    private var lastNotificationUpdateMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                VpnSessionRepository.appendLog(LogLevel.INFO, "Người dùng yêu cầu ngắt kết nối VPN")
                teardownSession(error = null)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_ANNOUNCE_LAN -> {
                val port = intent.getIntExtra(EXTRA_LAN_PORT, 0)
                val motd = intent.getStringExtra(EXTRA_LAN_MOTD)
                    ?: "${VpnSessionRepository.state.value.playerName} - HwightLAN"
                if (port in 1..65535) {
                    controlClient?.announceLanWorld(port, motd)
                    tunnelEngine?.broadcastHostLanBeacon(port, motd)
                    val myIp = VpnSessionRepository.state.value.myVirtualIp.ifBlank { "10.66.0.1" }
                    VpnSessionRepository.update {
                        it.copy(
                            manualLanPort = port.toString(),
                            lanWorld = LanWorldInfo(
                                hostPeerId = it.myPeerId,
                                hostIp = myIp,
                                port = port,
                                motd = motd
                            )
                        )
                    }
                    VpnSessionRepository.appendLog(LogLevel.INFO, "Đã đồng bộ cổng Minecraft LAN: $myIp:$port")
                }
                return START_STICKY
            }

            ACTION_TOGGLE_TURBO -> {
                val enabled = intent.getBooleanExtra(EXTRA_TURBO_ENABLED, true)
                tunnelEngine?.setGamingTurboEnabled(enabled)
                VpnSessionRepository.update { it.copy(gamingTurboEnabled = enabled) }
                return START_STICKY
            }

            ACTION_CONNECT -> {
                // Enter Foreground immediately to comply with Android 8-15 5s FGS rule
                startForegroundCompat(buildNotification("Đang kết nối...", "Đang thiết lập phòng LAN ảo", null))

                val isHostMode = intent.getBooleanExtra(EXTRA_IS_HOST, true)
                serverWsUrl = intent.getStringExtra(EXTRA_SERVER_URL).orEmpty()
                udpPortOverride = intent.getIntExtra(EXTRA_UDP_PORT, 0)
                val roomName = intent.getStringExtra(EXTRA_ROOM_NAME).orEmpty().ifBlank { "Minecraft LAN" }
                val roomCode = intent.getStringExtra(EXTRA_ROOM_CODE).orEmpty().uppercase()
                val password = intent.getStringExtra(EXTRA_PASSWORD).orEmpty()
                val playerName = intent.getStringExtra(EXTRA_PLAYER_NAME).orEmpty().ifBlank { "Player" }

                teardownSession(error = null, keepForeground = true)
                acquireWakeLock()
                registerNetworkChangeCallback()

                VpnSessionRepository.update {
                    it.copy(
                        connectionState = ConnectionState.CONNECTING,
                        serverUrl = serverWsUrl,
                        playerName = playerName,
                        isHost = isHostMode,
                        errorMessage = null
                    )
                }
                VpnSessionRepository.appendLog(LogLevel.INFO, "Đang kết nối Server điều phối: $serverWsUrl")

                val localIp = detectLocalIpv4Address()
                val client = ControlPlaneClient(serviceScope, this)
                controlClient = client

                if (isHostMode) {
                    client.connectAndCreateRoom(
                        wsUrl = serverWsUrl,
                        roomName = roomName,
                        password = password,
                        playerName = playerName,
                        localIp = localIp,
                        localUdpPort = 0
                    )
                } else {
                    client.connectAndJoinRoom(
                        wsUrl = serverWsUrl,
                        roomCode = roomCode,
                        password = password,
                        playerName = playerName,
                        localIp = localIp,
                        localUdpPort = 0
                    )
                }
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onConnected() {
        VpnSessionRepository.appendLog(LogLevel.INFO, "WebSocket điều phối đã kết nối thành công")
    }

    override fun onRoomJoined(result: RoomJoinResult) {
        VpnSessionRepository.appendLog(
            LogLevel.INFO,
            "Đã vào phòng ${result.roomCode} (${result.roomName}) — IP ảo: ${result.virtualIp}"
        )

        // Establish Android Layer-3 TUN interface with Split Tunneling
        val pfd = establishVirtualLanTun(result)
        if (pfd == null) {
            val msg = "Không thể khởi tạo giao diện TUN (quyền VPN chưa được cấp hoặc bị ứng dụng khác chiếm)"
            VpnSessionRepository.appendLog(LogLevel.ERROR, msg)
            teardownSession(error = msg)
            stopSelf()
            return
        }

        // Replace previous tunnel if reconnecting cleanly
        tunnelEngine?.stop()
        try {
            tunInterface?.close()
        } catch (_: Exception) {
        }
        tunInterface = pfd

        val effectiveUdpPort = if (udpPortOverride > 0) udpPortOverride else result.udpPort
        val serverHost = ControlPlaneClient.extractHostFromWsUrl(serverWsUrl)
        val localIp = detectLocalIpv4Address()
        val localGlobalIpv6 = detectGlobalIpv6Address()

        val engine = TunnelEngine(
            vpnService = this,
            tunFd = pfd,
            scope = serviceScope,
            serverHost = serverHost,
            serverUdpPort = effectiveUdpPort,
            roomCode = result.roomCode,
            myPeerId = result.peerId,
            myVirtualIp = result.virtualIp,
            isHost = result.isHost,
            localWifiIp = localIp,
            localGlobalIpv6 = localGlobalIpv6,
            sessionKeyBase64 = result.sessionKey,
            sendWsRelayFrame = { frameBytes -> controlClient?.sendBinaryFrame(frameBytes) ?: false },
            onStunEndpointDiscovered = { pubIp, pubPort, pubIpv6, pubIpv6Port, localPort ->
                controlClient?.publishStunEndpoint(pubIp, pubPort, pubIpv6, pubIpv6Port, localIp, localPort)
            },
            onRequestPunchSync = { controlClient?.sendPunchSync() },
            onStatsUpdate = { peers, tx, rx, pubEp ->
                VpnSessionRepository.update {
                    it.copy(
                        peers = peers,
                        txPackets = tx,
                        rxPackets = rx,
                        myPublicEndpoint = pubEp
                    )
                }
                maybeRefreshNotification()
            },
            onHostMinecraftLanDetected = { port, motd ->
                if (port != lastDetectedLanPort) {
                    lastDetectedLanPort = port
                    VpnSessionRepository.appendLog(LogLevel.P2P, "Tự động phát hiện Minecraft Open to LAN: cổng $port ($motd)")
                    controlClient?.announceLanWorld(port, motd)
                    VpnSessionRepository.update {
                        it.copy(
                            manualLanPort = port.toString(),
                            lanWorld = LanWorldInfo(
                                hostPeerId = result.peerId,
                                hostIp = result.virtualIp,
                                port = port,
                                motd = motd
                            )
                        )
                    }
                }
            },
            onClientMinecraftLanReceived = { hostPeerId, hostIp, port, motd ->
                val current = VpnSessionRepository.state.value.lanWorld
                if (current == null || current.port != port || current.hostIp != hostIp) {
                    VpnSessionRepository.appendLog(
                        LogLevel.P2P,
                        "Đã nhận thế giới Minecraft LAN từ $hostIp:$port -> bơm vào Multiplayer!"
                    )
                }
                VpnSessionRepository.update {
                    it.copy(
                        lanWorld = LanWorldInfo(
                            hostPeerId = hostPeerId,
                            hostIp = hostIp,
                            port = port,
                            motd = motd
                        )
                    )
                }
            },
            onLog = { level, msg -> VpnSessionRepository.appendLog(level, msg) }
        )
        tunnelEngine = engine
        engine.start(result.peers)

        // Start backup Wi-Fi Multicast sniffer on Host device
        hostLanSniffer?.stop()
        if (result.isHost) {
            hostLanSniffer = HostLanMulticastSniffer(
                context = this,
                onBeaconCaptured = { beacon, raw ->
                    if (beacon.port != lastDetectedLanPort) {
                        lastDetectedLanPort = beacon.port
                        VpnSessionRepository.appendLog(
                            LogLevel.P2P,
                            "Sniffer bắt được Minecraft Open-to-LAN: cổng ${beacon.port} (${beacon.motd})"
                        )
                        controlClient?.announceLanWorld(beacon.port, beacon.motd)
                        VpnSessionRepository.update {
                            it.copy(
                                manualLanPort = beacon.port.toString(),
                                lanWorld = LanWorldInfo(
                                    hostPeerId = result.peerId,
                                    hostIp = result.virtualIp,
                                    port = beacon.port,
                                    motd = beacon.motd
                                )
                            )
                        }
                    }
                    tunnelEngine?.broadcastHostLanBeacon(beacon.port, beacon.motd, raw)
                },
                onLog = { msg -> VpnSessionRepository.appendLog(LogLevel.INFO, msg) }
            ).also { it.start() }
        }

        VpnSessionRepository.update {
            it.copy(
                connectionState = ConnectionState.CONNECTED,
                isHost = result.isHost,
                roomCode = result.roomCode,
                roomName = result.roomName,
                udpPort = effectiveUdpPort,
                myPeerId = result.peerId,
                myVirtualIp = result.virtualIp,
                peers = result.peers,
                lanWorld = result.lanWorld,
                errorMessage = null
            )
        }

        updateNotificationNow()
    }

    override fun onPeersUpdated(peers: List<PeerInfo>, lanWorld: LanWorldInfo?) {
        tunnelEngine?.updatePeers(peers)
        VpnSessionRepository.update { state ->
            state.copy(
                peers = peers,
                lanWorld = lanWorld ?: state.lanWorld
            )
        }
    }

    override fun onLanWorldUpdated(lanWorld: LanWorldInfo?) {
        VpnSessionRepository.update { it.copy(lanWorld = lanWorld) }
        if (lanWorld != null) {
            VpnSessionRepository.appendLog(
                LogLevel.INFO,
                "Cập nhật địa chỉ Direct Connect: ${lanWorld.directAddress} (${lanWorld.motd})"
            )
        }
    }

    override fun onBinaryRelayFrame(data: ByteArray) {
        tunnelEngine?.onWebSocketRelayFrame(data)
    }

    override fun onPunchNow(fromPeerId: Int) {
        tunnelEngine?.triggerImmediatePunchBurst(fromPeerId)
    }

    override fun onServerError(code: String, message: String) {
        VpnSessionRepository.appendLog(LogLevel.ERROR, "[$code] $message")
        teardownSession(error = message)
        stopSelf()
    }

    override fun onReconnecting(attempt: Int, reason: String) {
        VpnSessionRepository.appendLog(LogLevel.WARN, "Mất tín hiệu điều phối #$attempt: $reason")
        VpnSessionRepository.update { it.copy(connectionState = ConnectionState.RECONNECTING) }
        updateNotificationNow()

        // Auto-failover: if configured IP fails (e.g. switched from Home Wi-Fi to Neighbor Wi-Fi / 4G),
        // automatically switch to live LAN Server OR Public Cloud WSS Relay!
        if (attempt == 1 || attempt % 3 == 0) {
            serviceScope.launch {
                val res = ServerAutoDiscovery.resolveBestServer(
                    context = applicationContext,
                    savedWsUrl = serverWsUrl,
                    savedUdpPort = udpPortOverride.takeIf { it in 1..65535 } ?: 41820
                )
                val discovered = res.selected ?: return@launch
                val currentNormalized = ControlPlaneClient.normalizeWsUrl(serverWsUrl)
                if (discovered.wsUrl != currentNormalized) {
                    serverWsUrl = discovered.wsUrl
                    udpPortOverride = discovered.udpPort
                    getSharedPreferences("hwightlan_prefs", Context.MODE_PRIVATE)
                        .edit()
                        .putString("server_url", discovered.wsUrl)
                        .putInt("udp_port", discovered.udpPort)
                        .apply()

                    VpnSessionRepository.update {
                        it.copy(serverUrl = discovered.wsUrl, udpPort = discovered.udpPort)
                    }
                    VpnSessionRepository.appendLog(
                        LogLevel.P2P,
                        "Tự chuyển sang ${discovered.sourceLabel}: ${discovered.wsUrl} (${discovered.latencyMs}ms)"
                    )
                    controlClient?.switchServerUrl(discovered.wsUrl)
                }
            }
        }
    }

    override fun onDisconnected(reason: String) {
        VpnSessionRepository.appendLog(LogLevel.INFO, reason)
    }

    /**
     * Builds Android Layer-3 TUN interface with strict Split Tunneling:
     * ONLY 10.66.0.0/24 (Virtual LAN) and 224.0.2.60/32 (Minecraft LAN Multicast)
     * enter TUN. All regular Internet traffic bypasses VPN completely!
     */
    private fun establishVirtualLanTun(result: RoomJoinResult): ParcelFileDescriptor? {
        return try {
            val builder = Builder()
                .setSession("HwightLAN-${result.roomCode}")
                .setMtu(TUN_MTU)
                .addAddress(result.virtualIp, result.subnetMask)
                // Split Tunneling: ONLY route virtual LAN subnet & Minecraft LAN multicast group
                .addRoute("10.66.0.0", 24)
                .addRoute("224.0.2.60", 32)
                .setBlocking(true)

            // Prevent HwightLAN's own signaling/UDP tunnel sockets from ever looping into TUN
            try {
                builder.addDisallowedApplication(packageName)
            } catch (_: Exception) {
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                builder.setMetered(false)
            }
            builder.establish()
        } catch (e: Exception) {
            VpnSessionRepository.appendLog(LogLevel.ERROR, "Lỗi tạo TUN: ${e.message}")
            null
        }
    }

    private fun registerNetworkChangeCallback() {
        unregisterNetworkChangeCallback()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        var seenInitialNetwork = false
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (!seenInitialNetwork) {
                    seenInitialNetwork = true
                    return
                }
                tunnelEngine?.onUnderlyingNetworkChanged()
                controlClient?.triggerImmediateReconnect()
            }
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
        }
    }

    private fun unregisterNetworkChangeCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HwightLAN::TunnelWakeLock")?.apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L) // Up to 6h gaming session safety timeout
            }
        } catch (_: Exception) {
        }
        // Disable Android 802.11 Wi-Fi Power-Save DTIM sleep (eliminates 300-500ms ping spikes!)
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLowLatencyLock = wm?.createWifiLock(lockMode, "HwightLAN::LowLatencyGaming")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        try {
            if (wifiLowLatencyLock?.isHeld == true) wifiLowLatencyLock?.release()
        } catch (_: Exception) {
        }
        wifiLowLatencyLock = null
    }

    private fun teardownSession(error: String?, keepForeground: Boolean = false) {
        lastDetectedLanPort = 0
        unregisterNetworkChangeCallback()

        hostLanSniffer?.stop()
        hostLanSniffer = null

        tunnelEngine?.stop()
        tunnelEngine = null

        controlClient?.disconnect()
        controlClient = null

        try {
            tunInterface?.close()
        } catch (_: Exception) {
        }
        tunInterface = null

        releaseWakeLock()

        if (!keepForeground) {
            VpnSessionRepository.resetDisconnected(error)
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onRevoke() {
        VpnSessionRepository.appendLog(LogLevel.WARN, "Hệ thống Android đã thu hồi quyền VPN")
        teardownSession(error = "Quyền VPN đã bị thu hồi bởi hệ thống")
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        teardownSession(error = null)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.vpn_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.vpn_notification_channel_desc)
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun maybeRefreshNotification() {
        val now = System.currentTimeMillis()
        if (now - lastNotificationUpdateMs < 3_000L) return
        lastNotificationUpdateMs = now
        updateNotificationNow()
    }

    private fun updateNotificationNow() {
        val s = VpnSessionRepository.state.value
        val title = when (s.connectionState) {
            ConnectionState.CONNECTED -> "HwightLAN • ${s.roomName} [${s.roomCode}]"
            ConnectionState.RECONNECTING -> "HwightLAN • Đang kết nối lại..."
            else -> "HwightLAN • Đang kết nối..."
        }
        val pingLabel = s.averagePingMs?.let { " • Ping ${it}ms" } ?: ""
        val subtitle = if (s.myVirtualIp.isNotBlank()) {
            "IP ảo: ${s.myVirtualIp}$pingLabel • ${s.peers.size} người chơi"
        } else {
            "Đang cấp IP mạng LAN ảo 10.66.0.x"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIFICATION_ID, buildNotification(title, subtitle, s.lanWorld?.directAddress))
    }

    private fun buildNotification(title: String, content: String, lanAddress: String?): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val disconnectIntent = Intent(this, HwightVpnService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = PendingIntent.getService(
            this,
            101,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val fullText = if (!lanAddress.isNullOrBlank()) "$content\nMC LAN: $lanAddress" else content

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(fullText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(0, "Ngắt kết nối", disconnectPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun detectLocalIpv4Address(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.name.startsWith("tun")) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (!ip.startsWith("10.66.0.")) return ip
                    }
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * Detects a globally routable IPv6 Unicast address (2000::/3) assigned by Vietnamese
     * fiber/4G/5G ISPs (Viettel, VNPT, FPT) for zero-NAT direct P2P hole punching.
     */
    private fun detectGlobalIpv6Address(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback || nif.name.startsWith("tun")) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address &&
                        !addr.isLoopbackAddress &&
                        !addr.isLinkLocalAddress &&
                        !addr.isSiteLocalAddress &&
                        !addr.isMulticastAddress
                    ) {
                        val raw = addr.address
                        // Global Unicast IPv6 starts with binary 001 (2000::/3)
                        if (raw.size == 16 && (raw[0].toInt() and 0xE0) == 0x20) {
                            return addr.hostAddress.orEmpty().substringBefore('%')
                        }
                    }
                }
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        const val TUN_MTU = 1280
        const val NOTIFICATION_CHANNEL_ID = "hwightlan_vpn_channel"
        const val NOTIFICATION_ID = 4445

        const val ACTION_CONNECT = "com.hwightlan.app.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.hwightlan.app.ACTION_DISCONNECT"
        const val ACTION_ANNOUNCE_LAN = "com.hwightlan.app.ACTION_ANNOUNCE_LAN"
        const val ACTION_TOGGLE_TURBO = "com.hwightlan.app.ACTION_TOGGLE_TURBO"

        const val EXTRA_TURBO_ENABLED = "extra_turbo_enabled"

        const val EXTRA_IS_HOST = "extra_is_host"
        const val EXTRA_SERVER_URL = "extra_server_url"
        const val EXTRA_UDP_PORT = "extra_udp_port"
        const val EXTRA_ROOM_NAME = "extra_room_name"
        const val EXTRA_ROOM_CODE = "extra_room_code"
        const val EXTRA_PASSWORD = "extra_password"
        const val EXTRA_PLAYER_NAME = "extra_player_name"
        const val EXTRA_LAN_PORT = "extra_lan_port"
        const val EXTRA_LAN_MOTD = "extra_lan_motd"
    }
}
