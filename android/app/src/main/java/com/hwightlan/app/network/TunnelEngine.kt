package com.hwightlan.app.network

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import com.hwightlan.app.model.LogLevel
import com.hwightlan.app.model.PeerInfo
import com.hwightlan.app.model.TransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Ultra-Low-Latency Gaming Layer-3 TUN <-> 3-Tier Encrypted Data Plane Engine.
 *
 * Anti-Spike & Low-Ping Engineering:
 *  1) Dedicated Urgent-Priority Packet Threads (Process.THREAD_PRIORITY_URGENT_DISPLAY = -8)
 *     so Minecraft Java CPU load never starves TUN/UDP packet loops.
 *  2) DSCP Expedited Forwarding QoS (trafficClass = 0xB8 / WMM AC_VO) so Wi-Fi routers
 *     prioritize HwightLAN UDP packets over background streaming traffic.
 *  3) Dual-Stack Global IPv6 Direct P2P + Synchronized 5-Wave Punch Burst + IPv4 Port-Stride Spray.
 *  4) 1-Second Ping/Pong with instant UI telemetry + active NAT pinhole keepalive.
 */
class TunnelEngine(
    private val vpnService: VpnService,
    private val tunFd: ParcelFileDescriptor,
    private val scope: CoroutineScope,
    private val serverHost: String,
    private val serverUdpPort: Int,
    private val roomCode: String,
    private val myPeerId: Int,
    private val myVirtualIp: String,
    private val isHost: Boolean,
    private val localWifiIp: String,
    private val localGlobalIpv6: String,
    sessionKeyBase64: String,
    private val sendWsRelayFrame: (ByteArray) -> Boolean,
    private val onStunEndpointDiscovered: (publicIp: String, publicPort: Int, publicIpv6: String, publicIpv6Port: Int, localPort: Int) -> Unit,
    private val onRequestPunchSync: () -> Unit,
    private val onStatsUpdate: (peers: List<PeerInfo>, tx: Long, rx: Long, publicEndpoint: String) -> Unit,
    private val onHostMinecraftLanDetected: (port: Int, motd: String) -> Unit,
    private val onClientMinecraftLanReceived: (hostPeerId: Int, hostIp: String, port: Int, motd: String) -> Unit,
    private val onLog: (LogLevel, String) -> Unit
) {
    private class PeerRuntime(
        @Volatile var info: PeerInfo,
        @Volatile var publicEndpoint: InetSocketAddress? = null,
        @Volatile var publicIpv6Endpoint: InetSocketAddress? = null,
        @Volatile var localEndpoint: InetSocketAddress? = null,
        @Volatile var directEndpoint: InetSocketAddress? = null,
        @Volatile var lastDirectSeenMs: Long = 0L,
        @Volatile var lastPunchSentMs: Long = 0L,
        @Volatile var lastPingSentNs: Long = 0L,
        @Volatile var lastPingSeq: Long = 0L,
        @Volatile var pingMs: Int? = null,
        @Volatile var transportMode: TransportMode = TransportMode.CONNECTING
    )

    private val running = AtomicBoolean(false)
    private val roomHash = WireProtocol.computeRoomHash(roomCode)
    private val crypto = RoomCrypto(sessionKeyBase64, myPeerId)

    private val tunInput = FileInputStream(tunFd.fileDescriptor)
    private val tunOutput = FileOutputStream(tunFd.fileDescriptor)
    private val tunWriteLock = Any()

    @Volatile
    private var udpSocket: DatagramSocket? = null
    @Volatile
    private var relayAddress: InetSocketAddress? = null
    @Volatile
    private var stunTargets: StunClient.DualStackStunTargets? = null
    @Volatile
    private var lastUdpRegisterAckMs: Long = 0L
    @Volatile
    private var observedPublicIpv4: String = ""
    @Volatile
    private var observedPublicIpv4Port: Int = 0
    @Volatile
    private var observedPublicIpv6: String = localGlobalIpv6
    @Volatile
    private var observedPublicIpv6Port: Int = 0
    @Volatile
    private var observedPublicEndpoint: String = ""
    @Volatile
    private var symmetricNatDetected: Boolean = false
    @Volatile
    private var activeHostLanBeacon: ByteArray? = null

    private val peers = ConcurrentHashMap<Int, PeerRuntime>()
    private val txPackets = AtomicLong(0)
    private val rxPackets = AtomicLong(0)
    private val pingSeqGenerator = AtomicLong(1)

    private var tunReaderThread: Thread? = null
    private var udpReaderThread: Thread? = null
    private var maintenanceJob: Job? = null

    fun start(initialPeers: List<PeerInfo>) {
        if (!running.compareAndSet(false, true)) return
        updatePeers(initialPeers)

        scope.launch(Dispatchers.IO) {
            try {
                stunTargets = StunClient.resolveDualStackTargets()
                relayAddress = try {
                    InetSocketAddress(InetAddress.getByName(serverHost), serverUdpPort)
                } catch (_: Exception) {
                    null
                }

                // Dual-stack DatagramSocket with WMM AC_VO / DSCP EF gaming QoS priority
                val sock = DatagramSocket().apply {
                    receiveBufferSize = 512 * 1024
                    sendBufferSize = 512 * 1024
                    try {
                        trafficClass = 0xB8 // DSCP EF (46 << 2) -> Wi-Fi WMM Real-Time Gaming priority
                    } catch (_: Exception) {
                    }
                }
                val protected = vpnService.protect(sock)
                if (!protected) {
                    onLog(LogLevel.WARN, "VpnService.protect() trả về false (đã có addDisallowedApplication bảo vệ)")
                }
                udpSocket = sock
                observedPublicIpv6Port = if (localGlobalIpv6.isNotBlank()) sock.localPort else 0

                val ipv6Hint = if (localGlobalIpv6.isNotBlank()) " + IPv6 0-NAT" else ""
                onLog(LogLevel.INFO, "Mở Gaming UDP :${sock.localPort} (QoS DSCP-EF + Wi-Fi Low-Latency$ipv6Hint)")

                if (localGlobalIpv6.isNotBlank()) {
                    observedPublicEndpoint = "[$localGlobalIpv6]:${sock.localPort}"
                    onStunEndpointDiscovered("", 0, localGlobalIpv6, sock.localPort, sock.localPort)
                }

                // Launch dedicated Urgent-Priority OS threads so Minecraft CPU never causes ping spikes
                tunReaderThread = Thread({
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                    } catch (_: Exception) {
                    }
                    runTunReaderLoop()
                }, "HwightLAN-TUN-RT").apply {
                    isDaemon = true
                    start()
                }

                udpReaderThread = Thread({
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                    } catch (_: Exception) {
                    }
                    runUdpReaderLoop(sock)
                }, "HwightLAN-UDP-RT").apply {
                    isDaemon = true
                    start()
                }

                maintenanceJob = scope.launch(Dispatchers.IO) { runMaintenanceLoop() }

                sendDualStackStunDiscovery()
                sendUdpRegister()
                triggerImmediatePunchBurst()
            } catch (e: Exception) {
                onLog(LogLevel.ERROR, "Không thể khởi chạy UDP Tunnel: ${e.message}")
            }
        }
    }

    fun updatePeers(peerList: List<PeerInfo>) {
        val activeIds = peerList.map { it.peerId }.toSet()
        peers.keys.filter { it !in activeIds }.forEach { peers.remove(it) }

        val defaultRelayMode = if (isUdpRelayAlive(SystemClock.elapsedRealtime())) {
            TransportMode.RELAY
        } else {
            TransportMode.RELAY_WSS
        }

        var shouldBurstPunch = false
        for (p in peerList) {
            val existing = peers[p.peerId]
            val pubAddr = parseSocketAddressSafe(p.publicIp, p.publicPort)
            val pubV6Addr = parseSocketAddressSafe(p.publicIpv6, p.publicIpv6Port)
            val locAddr = parseSocketAddressSafe(p.localIp, p.localUdpPort)

            if (existing == null) {
                peers[p.peerId] = PeerRuntime(
                    info = p,
                    publicEndpoint = pubAddr,
                    publicIpv6Endpoint = pubV6Addr,
                    localEndpoint = locAddr,
                    transportMode = if (p.isSelf) TransportMode.DIRECT else defaultRelayMode
                )
                if (!p.isSelf && (pubAddr != null || pubV6Addr != null || locAddr != null)) {
                    shouldBurstPunch = true
                }
            } else {
                val endpointChanged =
                    existing.publicEndpoint != pubAddr ||
                        existing.publicIpv6Endpoint != pubV6Addr ||
                        existing.localEndpoint != locAddr
                existing.info = p
                if (pubAddr != null) existing.publicEndpoint = pubAddr
                if (pubV6Addr != null) existing.publicIpv6Endpoint = pubV6Addr
                if (locAddr != null) existing.localEndpoint = locAddr
                if (endpointChanged && !p.isSelf) {
                    existing.lastPunchSentMs = 0L
                    shouldBurstPunch = true
                }
            }
        }
        publishStats()

        if (shouldBurstPunch && running.get()) {
            onRequestPunchSync()
            triggerImmediatePunchBurst()
        }
    }

    fun triggerImmediatePunchBurst(onlyPeerId: Int = -1) {
        if (!running.get()) return
        scope.launch(Dispatchers.IO) {
            val sock = udpSocket ?: return@launch
            for (wave in 1..5) {
                if (!running.get() || sock.isClosed) break
                val now = SystemClock.elapsedRealtime()
                var anyPending = false

                for (peer in peers.values) {
                    if (peer.info.isSelf) continue
                    if (onlyPeerId > 0 && peer.info.peerId != onlyPeerId) continue

                    val directAlive = peer.directEndpoint != null && (now - peer.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS
                    if (directAlive) continue
                    anyPending = true
                    peer.lastPunchSentMs = now

                    val punch = WireProtocol.encode(
                        type = WireProtocol.TYPE_PUNCH,
                        roomHash = roomHash,
                        srcPeerId = myPeerId,
                        dstPeerId = peer.info.peerId
                    )

                    peer.publicIpv6Endpoint?.let { sendDatagramSafe(sock, punch, it) }
                    peer.publicEndpoint?.let { sendDatagramSafe(sock, punch, it) }
                    peer.localEndpoint?.let { sendDatagramSafe(sock, punch, it) }

                    if (wave == 2 || wave == 4) {
                        peer.publicEndpoint?.let { base ->
                            for (delta in PORT_STRIDE_OFFSETS) {
                                val candidatePort = base.port + delta
                                if (candidatePort in 1024..65535) {
                                    sendDatagramSafe(sock, punch, InetSocketAddress(base.address, candidatePort))
                                }
                            }
                        }
                    }
                }
                if (!anyPending) break
                delay(140L)
            }
        }
    }

    fun onWebSocketRelayFrame(rawBytes: ByteArray) {
        if (!running.get()) return
        val frame = WireProtocol.decode(rawBytes, rawBytes.size) ?: return
        if (frame.roomHash != roomHash) return
        handleRelayedOrControlFrame(frame, senderAddr = null, cameViaWss = true)
    }

    fun broadcastHostLanBeacon(port: Int, motd: String, rawOverride: ByteArray? = null) {
        if (port !in 1..65535) {
            activeHostLanBeacon = null
            return
        }
        val payload = rawOverride ?: MinecraftLanParser.buildPayload(motd, port)
        activeHostLanBeacon = payload
        scope.launch(Dispatchers.IO) {
            sendLanBeaconToRoom(payload)
        }
    }

    fun onUnderlyingNetworkChanged() {
        if (!running.get()) return
        onLog(LogLevel.WARN, "Phát hiện đổi mạng (Wi-Fi/4G) — đang truy vấn lại STUN IPv6/IPv4 & đục lỗ P2P...")
        scope.launch(Dispatchers.IO) {
            lastUdpRegisterAckMs = 0L
            observedPublicIpv4 = ""
            observedPublicIpv4Port = 0
            symmetricNatDetected = false
            for (runtime in peers.values) {
                if (!runtime.info.isSelf) {
                    runtime.lastDirectSeenMs = 0L
                    runtime.directEndpoint = null
                    runtime.transportMode = TransportMode.RELAY_WSS
                    runtime.lastPunchSentMs = 0L
                }
            }
            sendDualStackStunDiscovery()
            sendUdpRegister()
            delay(350)
            triggerImmediatePunchBurst()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        maintenanceJob?.cancel()
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null
        try {
            tunInput.close()
        } catch (_: Exception) {
        }
        try {
            tunOutput.close()
        } catch (_: Exception) {
        }
        tunReaderThread?.interrupt()
        udpReaderThread?.interrupt()
        tunReaderThread = null
        udpReaderThread = null
    }

    private fun runTunReaderLoop() {
        val buffer = ByteArray(2048)
        while (running.get()) {
            val readLen = try {
                tunInput.read(buffer)
            } catch (_: Exception) {
                if (running.get()) onLog(LogLevel.WARN, "Luồng đọc TUN đã dừng")
                break
            }
            if (readLen <= 0) continue

            val parsed = Ipv4PacketUtil.parseIpv4(buffer, readLen) ?: continue

            if (Ipv4PacketUtil.isMinecraftMulticast(parsed.dstIpInt) &&
                parsed.protocol == Ipv4PacketUtil.PROTO_UDP &&
                parsed.dstPort == Ipv4PacketUtil.MINECRAFT_LAN_PORT
            ) {
                val udpPayload = Ipv4PacketUtil.extractUdpPayload(buffer, parsed) ?: continue
                val beacon = MinecraftLanParser.parse(udpPayload)
                if (beacon != null) {
                    activeHostLanBeacon = udpPayload
                    onHostMinecraftLanDetected(beacon.port, beacon.motd)
                    sendLanBeaconToRoom(udpPayload)
                }
                continue
            }

            if (!Ipv4PacketUtil.isVirtualSubnet(parsed.dstIpInt)) continue

            val dstPeerId = parsed.dstPeerId
            if (dstPeerId == myPeerId || dstPeerId == 0) continue

            if (parsed.protocol == Ipv4PacketUtil.PROTO_TCP) {
                Ipv4PacketUtil.clampTcpSynMss(buffer, parsed, maxMss = 1240)
            }

            val encryptedPayload = crypto.encrypt(buffer, 0, parsed.totalLength)

            if (dstPeerId == WireProtocol.BROADCAST_PEER_ID) {
                for (target in peers.values) {
                    if (target.info.isSelf) continue
                    sendEncryptedDataToPeer(target, encryptedPayload)
                }
            } else {
                val target = peers[dstPeerId] ?: continue
                sendEncryptedDataToPeer(target, encryptedPayload)
            }
            txPackets.incrementAndGet()
        }
    }

    private fun sendEncryptedDataToPeer(target: PeerRuntime, encryptedPayload: ByteArray) {
        val sock = udpSocket
        val now = SystemClock.elapsedRealtime()
        val directEp = target.directEndpoint

        // Tier 1: P2P Direct UDP (Global IPv6 or IPv4)
        if (sock != null && directEp != null && (now - target.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS) {
            val frame = WireProtocol.encode(
                type = WireProtocol.TYPE_DATA_DIRECT,
                roomHash = roomHash,
                srcPeerId = myPeerId,
                dstPeerId = target.info.peerId,
                payload = encryptedPayload,
                flags = WireProtocol.FLAG_ENCRYPTED
            )
            sendDatagramSafe(sock, frame, directEp)
            return
        }

        val relayFrame = WireProtocol.encode(
            type = WireProtocol.TYPE_DATA_RELAY,
            roomHash = roomHash,
            srcPeerId = myPeerId,
            dstPeerId = target.info.peerId,
            payload = encryptedPayload,
            flags = WireProtocol.FLAG_ENCRYPTED
        )

        // Tier 2: UDP Relay 41820
        val udpRelay = relayAddress
        if (sock != null && udpRelay != null && isUdpRelayAlive(now)) {
            if (isDirectMode(target.transportMode)) {
                target.transportMode = TransportMode.RELAY
                onLog(LogLevel.WARN, "P2P với ${target.info.playerName} gián đoạn -> chuyển UDP Relay")
            }
            sendDatagramSafe(sock, relayFrame, udpRelay)
            return
        }

        // Tier 3: Universal WebSocket Binary Relay 443
        if (target.transportMode != TransportMode.RELAY_WSS) {
            target.transportMode = TransportMode.RELAY_WSS
            onLog(LogLevel.INFO, "Tạm chạy WSS Relay 443 với ${target.info.playerName} (đang đục lỗ P2P ngầm)")
        }
        sendWsRelayFrame(relayFrame)
    }

    private fun sendLanBeaconToRoom(beaconPayload: ByteArray) {
        val sock = udpSocket
        val encrypted = crypto.encrypt(beaconPayload)
        val now = SystemClock.elapsedRealtime()
        val udpAlive = isUdpRelayAlive(now)

        var sentViaRelayBroadcast = false
        for (target in peers.values) {
            if (target.info.isSelf) continue
            val directEp = target.directEndpoint
            if (sock != null && directEp != null && (now - target.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS) {
                val frame = WireProtocol.encode(
                    type = WireProtocol.TYPE_LAN_BEACON,
                    roomHash = roomHash,
                    srcPeerId = myPeerId,
                    dstPeerId = target.info.peerId,
                    payload = encrypted,
                    flags = WireProtocol.FLAG_ENCRYPTED
                )
                sendDatagramSafe(sock, frame, directEp)
            } else if (!sentViaRelayBroadcast) {
                val frame = WireProtocol.encode(
                    type = WireProtocol.TYPE_LAN_BEACON,
                    roomHash = roomHash,
                    srcPeerId = myPeerId,
                    dstPeerId = WireProtocol.BROADCAST_PEER_ID,
                    payload = encrypted,
                    flags = WireProtocol.FLAG_ENCRYPTED
                )
                val udpRelay = relayAddress
                if (sock != null && udpRelay != null && udpAlive) {
                    sendDatagramSafe(sock, frame, udpRelay)
                } else {
                    sendWsRelayFrame(frame)
                }
                sentViaRelayBroadcast = true
            }
        }
    }

    private fun runUdpReaderLoop(sock: DatagramSocket) {
        val recvBuf = ByteArray(2560)
        val packet = DatagramPacket(recvBuf, recvBuf.size)

        while (running.get() && !sock.isClosed) {
            try {
                sock.receive(packet)
            } catch (_: SocketException) {
                break
            } catch (_: Exception) {
                continue
            }

            if (StunClient.isStunResponse(packet.data, packet.length)) {
                val stunEp = StunClient.parseBindingResponse(packet.data, packet.length)
                if (stunEp != null) {
                    if (stunEp.isIpv6) {
                        val changed = observedPublicIpv6 != stunEp.publicIp || observedPublicIpv6Port != stunEp.publicPort
                        observedPublicIpv6 = stunEp.publicIp
                        observedPublicIpv6Port = stunEp.publicPort
                        if (changed) {
                            onLog(LogLevel.P2P, "STUN IPv6 Toàn cầu: [${stunEp.publicIp}]:${stunEp.publicPort}")
                        }
                    } else {
                        if (observedPublicIpv4Port > 0 && observedPublicIpv4Port != stunEp.publicPort && !symmetricNatDetected) {
                            symmetricNatDetected = true
                            onLog(LogLevel.WARN, "Phát hiện CGNAT IPv4 (cổng $observedPublicIpv4Port -> ${stunEp.publicPort}), ưu tiên P2P IPv6 + Port-Stride Spray")
                        }
                        observedPublicIpv4 = stunEp.publicIp
                        observedPublicIpv4Port = stunEp.publicPort
                    }

                    val displayEp = when {
                        observedPublicIpv6.isNotBlank() && observedPublicIpv6Port > 0 ->
                            "IPv6 :$observedPublicIpv6Port | $observedPublicIpv4:$observedPublicIpv4Port"
                        else -> "$observedPublicIpv4:$observedPublicIpv4Port"
                    }
                    if (displayEp != observedPublicEndpoint) {
                        observedPublicEndpoint = displayEp
                        publishStats()
                    }
                    onStunEndpointDiscovered(
                        observedPublicIpv4,
                        observedPublicIpv4Port,
                        observedPublicIpv6,
                        observedPublicIpv6Port,
                        sock.localPort
                    )
                }
                continue
            }

            val frame = WireProtocol.decode(packet.data, packet.length) ?: continue
            if (frame.roomHash != roomHash) continue
            val senderAddr = packet.socketAddress as? InetSocketAddress ?: continue

            when (frame.type) {
                WireProtocol.TYPE_REGISTER_ACK -> {
                    lastUdpRegisterAckMs = SystemClock.elapsedRealtime()
                }

                WireProtocol.TYPE_PUNCH -> {
                    val peer = peers[frame.srcPeerId]
                    if (peer != null && !peer.info.isSelf) {
                        val wasDirect = isDirectMode(peer.transportMode)
                        val mode = directModeFor(senderAddr)
                        peer.directEndpoint = senderAddr
                        peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        peer.transportMode = mode
                        if (!wasDirect) {
                            onLog(LogLevel.P2P, "Vượt NAT thành công! ${mode.label} với ${peer.info.playerName} (${senderAddr.address.hostAddress}:${senderAddr.port})")
                            publishStats()
                        }
                    }
                    val ack = WireProtocol.encode(
                        type = WireProtocol.TYPE_PUNCH_ACK,
                        roomHash = roomHash,
                        srcPeerId = myPeerId,
                        dstPeerId = frame.srcPeerId
                    )
                    sendDatagramSafe(sock, ack, senderAddr)
                }

                WireProtocol.TYPE_PUNCH_ACK -> {
                    val peer = peers[frame.srcPeerId] ?: continue
                    val wasDirect = isDirectMode(peer.transportMode)
                    val mode = directModeFor(senderAddr)
                    peer.directEndpoint = senderAddr
                    peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                    peer.transportMode = mode
                    if (!wasDirect) {
                        onLog(LogLevel.P2P, "${mode.label} đã mở với ${peer.info.playerName} (${senderAddr.address.hostAddress}:${senderAddr.port})")
                        publishStats()
                    }
                }

                else -> handleRelayedOrControlFrame(frame, senderAddr = senderAddr, cameViaWss = false)
            }
        }
    }

    private fun handleRelayedOrControlFrame(
        frame: WireProtocol.Frame,
        senderAddr: InetSocketAddress?,
        cameViaWss: Boolean
    ) {
        val sock = udpSocket
        val isFromUdpRelay = !cameViaWss && senderAddr != null && isRelayAddress(senderAddr)

        when (frame.type) {
            WireProtocol.TYPE_PING -> {
                val pong = WireProtocol.encode(
                    type = WireProtocol.TYPE_PONG,
                    roomHash = roomHash,
                    srcPeerId = myPeerId,
                    dstPeerId = frame.srcPeerId,
                    payload = frame.payload
                )
                when {
                    cameViaWss -> sendWsRelayFrame(pong)
                    isFromUdpRelay -> relayAddress?.let { if (sock != null) sendDatagramSafe(sock, pong, it) }
                    senderAddr != null && sock != null -> {
                        peers[frame.srcPeerId]?.let {
                            it.directEndpoint = senderAddr
                            it.lastDirectSeenMs = SystemClock.elapsedRealtime()
                            it.transportMode = directModeFor(senderAddr)
                        }
                        sendDatagramSafe(sock, pong, senderAddr)
                    }
                }
            }

            WireProtocol.TYPE_PONG -> {
                val peer = peers[frame.srcPeerId] ?: return
                val seq = Ipv4PacketUtil.decodeInt64BE(frame.payload, 0)
                if (seq == peer.lastPingSeq && peer.lastPingSentNs > 0L) {
                    val rttMs = ((System.nanoTime() - peer.lastPingSentNs) / 1_000_000L).toInt().coerceIn(1, 9999)
                    peer.pingMs = rttMs
                }
                val directAlive = (SystemClock.elapsedRealtime() - peer.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS
                when {
                    !cameViaWss && !isFromUdpRelay && senderAddr != null -> {
                        peer.directEndpoint = senderAddr
                        peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        peer.transportMode = directModeFor(senderAddr)
                    }
                    cameViaWss && !directAlive -> peer.transportMode = TransportMode.RELAY_WSS
                    isFromUdpRelay && !directAlive -> peer.transportMode = TransportMode.RELAY
                }
                // Update UI immediately on PONG instead of waiting for next maintenance tick!
                publishStats()
            }

            WireProtocol.TYPE_DATA_DIRECT, WireProtocol.TYPE_DATA_RELAY -> {
                if (!cameViaWss && frame.type == WireProtocol.TYPE_DATA_DIRECT && senderAddr != null && !isFromUdpRelay) {
                    peers[frame.srcPeerId]?.let {
                        it.directEndpoint = senderAddr
                        it.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        it.transportMode = directModeFor(senderAddr)
                    }
                }
                val rawIpPacket = if (frame.isEncrypted) {
                    crypto.decrypt(frame.payload)
                } else {
                    frame.payload
                } ?: return

                if (Ipv4PacketUtil.parseIpv4(rawIpPacket, rawIpPacket.size) != null) {
                    writePacketToTun(rawIpPacket)
                    rxPackets.incrementAndGet()
                }
            }

            WireProtocol.TYPE_LAN_BEACON -> {
                if (frame.srcPeerId == myPeerId) return
                val rawBeacon = if (frame.isEncrypted) {
                    crypto.decrypt(frame.payload)
                } else {
                    frame.payload
                } ?: return

                val parsedBeacon = MinecraftLanParser.parse(rawBeacon) ?: return
                val hostIp = "10.66.0.${frame.srcPeerId}"
                onClientMinecraftLanReceived(frame.srcPeerId, hostIp, parsedBeacon.port, parsedBeacon.motd)

                val injectedPackets = MinecraftLanParser.buildClientTunInjectionPackets(
                    hostVirtualIp = hostIp,
                    myVirtualIp = myVirtualIp,
                    beaconPayload = rawBeacon
                )
                for (pkt in injectedPackets) {
                    writePacketToTun(pkt)
                }
            }
        }
    }

    private suspend fun runMaintenanceLoop() {
        var tick = 0
        while (running.get() && scope.isActive) {
            delay(1_000L) // 1s cadence keeps Wi-Fi radio warm & delivers responsive live Ping
            tick += 1
            val sock = udpSocket ?: continue
            val now = SystemClock.elapsedRealtime()

            if (tick % 12 == 0) {
                sendUdpRegister()
            }
            if (tick % 24 == 0) {
                sendDualStackStunDiscovery()
            }

            // Re-broadcast Host's active Minecraft LAN beacon every 2s
            if (tick % 2 == 0) {
                activeHostLanBeacon?.let { beacon ->
                    if (isHost) {
                        sendLanBeaconToRoom(beacon)
                    }
                }
            }

            val udpAlive = isUdpRelayAlive(now)
            for (peer in peers.values) {
                if (peer.info.isSelf) continue

                val directEp = peer.directEndpoint
                val activeDirectEp = if (directEp != null && (now - peer.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS) directEp else null
                if (activeDirectEp != null) {
                    // Keep active P2P NAT pinhole warm every 4s
                    if (tick % 4 == 0) {
                        val keepalive = WireProtocol.encode(
                            type = WireProtocol.TYPE_PUNCH,
                            roomHash = roomHash,
                            srcPeerId = myPeerId,
                            dstPeerId = peer.info.peerId
                        )
                        sendDatagramSafe(sock, keepalive, activeDirectEp)
                    }
                } else {
                    peer.transportMode = if (udpAlive) TransportMode.RELAY else TransportMode.RELAY_WSS
                    if (now - peer.lastPunchSentMs >= 6_000L) {
                        triggerImmediatePunchBurst(peer.info.peerId)
                    }
                }

                // Measure live RTT Ping every 1s over active path
                val seq = pingSeqGenerator.getAndIncrement()
                peer.lastPingSeq = seq
                peer.lastPingSentNs = System.nanoTime()
                val pingFrame = WireProtocol.encode(
                    type = WireProtocol.TYPE_PING,
                    roomHash = roomHash,
                    srcPeerId = myPeerId,
                    dstPeerId = peer.info.peerId,
                    payload = Ipv4PacketUtil.encodeInt64BE(seq)
                )
                val udpRelay = relayAddress
                when {
                    activeDirectEp != null -> sendDatagramSafe(sock, pingFrame, activeDirectEp)
                    udpAlive && udpRelay != null -> sendDatagramSafe(sock, pingFrame, udpRelay)
                    else -> sendWsRelayFrame(pingFrame)
                }
            }

            if (tick % 2 == 0) {
                publishStats()
            }
        }
    }

    private suspend fun sendDualStackStunDiscovery() {
        val sock = udpSocket ?: return
        val targets = stunTargets ?: StunClient.resolveDualStackTargets().also { stunTargets = it }
        targets.ipv6Primary?.let { sendDatagramSafe(sock, StunClient.buildBindingRequest(), it) }
        targets.ipv4Primary?.let { sendDatagramSafe(sock, StunClient.buildBindingRequest(), it) }
        delay(300L)
        targets.ipv4Secondary?.let { sendDatagramSafe(sock, StunClient.buildBindingRequest(), it) }
    }

    private fun sendUdpRegister() {
        val sock = udpSocket ?: return
        val relay = relayAddress ?: return
        val payload = JSONObject().apply {
            put("localIp", localWifiIp)
            put("localUdpPort", sock.localPort)
        }.toString().toByteArray(Charsets.UTF_8)

        val frame = WireProtocol.encode(
            type = WireProtocol.TYPE_REGISTER,
            roomHash = roomHash,
            srcPeerId = myPeerId,
            dstPeerId = WireProtocol.SERVER_PEER_ID,
            payload = payload
        )
        sendDatagramSafe(sock, frame, relay)
    }

    private fun isDirectMode(mode: TransportMode): Boolean {
        return mode == TransportMode.DIRECT || mode == TransportMode.DIRECT_V6 || mode == TransportMode.DIRECT_V4
    }

    private fun directModeFor(addr: InetSocketAddress): TransportMode {
        return if (addr.address is Inet6Address) TransportMode.DIRECT_V6 else TransportMode.DIRECT_V4
    }

    private fun isUdpRelayAlive(nowMs: Long): Boolean {
        return lastUdpRegisterAckMs > 0L && (nowMs - lastUdpRegisterAckMs) <= UDP_RELAY_TIMEOUT_MS
    }

    private fun parseSocketAddressSafe(ip: String, port: Int): InetSocketAddress? {
        if (ip.isBlank() || port !in 1..65535) return null
        return try {
            InetSocketAddress(InetAddress.getByName(ip), port)
        } catch (_: Exception) {
            null
        }
    }

    private fun writePacketToTun(packet: ByteArray) {
        synchronized(tunWriteLock) {
            try {
                tunOutput.write(packet)
            } catch (_: Exception) {
            }
        }
    }

    private fun sendDatagramSafe(sock: DatagramSocket, data: ByteArray, dst: InetSocketAddress) {
        try {
            sock.send(DatagramPacket(data, data.size, dst))
        } catch (_: Exception) {
        }
    }

    private fun isRelayAddress(addr: InetSocketAddress): Boolean {
        val relay = relayAddress ?: return false
        return addr.port == relay.port && addr.address == relay.address
    }

    private fun publishStats() {
        val snapshot = peers.values
            .sortedBy { it.info.peerId }
            .map { rt ->
                rt.info.copy(
                    pingMs = if (rt.info.isSelf) 0 else rt.pingMs,
                    transportMode = if (rt.info.isSelf) TransportMode.DIRECT else rt.transportMode
                )
            }
        onStatsUpdate(snapshot, txPackets.get(), rxPackets.get(), observedPublicEndpoint)
    }

    companion object {
        private const val DIRECT_TIMEOUT_MS = 10_000L
        private const val UDP_RELAY_TIMEOUT_MS = 25_000L
        private val PORT_STRIDE_OFFSETS = intArrayOf(-2, -1, 1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 20)
    }
}
