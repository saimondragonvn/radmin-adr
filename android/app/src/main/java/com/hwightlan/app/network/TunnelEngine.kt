package com.hwightlan.app.network

import android.net.VpnService
import android.os.ParcelFileDescriptor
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
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Core Layer-3 TUN <-> 3-Tier Encrypted Data Plane Engine.
 *
 * Automatic 3-Tier Transport Waterfall (Zero-Drop):
 *  - Tier 1 (Lowest Ping): P2P Direct UDP Hole Punching using RFC 5389 Google/Cloudflare STUN
 *    running on the exact same protected DatagramSocket.
 *  - Tier 2 (Fast Relay): Server UDP Relay (port 41820) when available (VPS / Local PC).
 *  - Tier 3 (Universal 443 Fallback): WebSocket Binary Relay (wss:// port 443) — works on
 *    neighbor Wi-Fi, strict 4G/5G Symmetric NAT, and free HTTPS-only cloud hosts (Render/Cloudflare).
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
    sessionKeyBase64: String,
    private val sendWsRelayFrame: (ByteArray) -> Boolean,
    private val onStunEndpointDiscovered: (publicIp: String, publicPort: Int, localPort: Int) -> Unit,
    private val onStatsUpdate: (peers: List<PeerInfo>, tx: Long, rx: Long, publicEndpoint: String) -> Unit,
    private val onHostMinecraftLanDetected: (port: Int, motd: String) -> Unit,
    private val onClientMinecraftLanReceived: (hostPeerId: Int, hostIp: String, port: Int, motd: String) -> Unit,
    private val onLog: (LogLevel, String) -> Unit
) {
    private class PeerRuntime(
        @Volatile var info: PeerInfo,
        @Volatile var publicEndpoint: InetSocketAddress? = null,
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
    private var stunAddresses: List<InetSocketAddress> = emptyList()
    @Volatile
    private var lastUdpRegisterAckMs: Long = 0L
    @Volatile
    private var observedPublicEndpoint: String = ""
    @Volatile
    private var activeHostLanBeacon: ByteArray? = null

    private val peers = ConcurrentHashMap<Int, PeerRuntime>()
    private val txPackets = AtomicLong(0)
    private val rxPackets = AtomicLong(0)
    private val pingSeqGenerator = AtomicLong(1)

    private var tunReaderJob: Job? = null
    private var udpReaderJob: Job? = null
    private var maintenanceJob: Job? = null

    fun start(initialPeers: List<PeerInfo>) {
        if (!running.compareAndSet(false, true)) return
        updatePeers(initialPeers)

        scope.launch(Dispatchers.IO) {
            try {
                stunAddresses = StunClient.resolveStunAddresses()
                relayAddress = try {
                    InetSocketAddress(InetAddress.getByName(serverHost), serverUdpPort)
                } catch (_: Exception) {
                    null
                }

                val sock = DatagramSocket().apply {
                    receiveBufferSize = 512 * 1024
                    sendBufferSize = 512 * 1024
                }
                val protected = vpnService.protect(sock)
                if (!protected) {
                    onLog(LogLevel.WARN, "VpnService.protect() trả về false (đã có addDisallowedApplication bảo vệ)")
                }
                udpSocket = sock
                onLog(LogLevel.INFO, "Mở UDP cục bộ :${sock.localPort} + STUN Google/Cloudflare + WSS Relay 443")

                tunReaderJob = scope.launch(Dispatchers.IO) { runTunReaderLoop() }
                udpReaderJob = scope.launch(Dispatchers.IO) { runUdpReaderLoop(sock) }
                maintenanceJob = scope.launch(Dispatchers.IO) { runMaintenanceLoop() }

                sendStunDiscovery()
                sendUdpRegister()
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

        for (p in peerList) {
            val existing = peers[p.peerId]
            val pubAddr = if (p.publicIp.isNotBlank() && p.publicPort > 0) {
                try {
                    InetSocketAddress(InetAddress.getByName(p.publicIp), p.publicPort)
                } catch (_: Exception) {
                    null
                }
            } else null

            val locAddr = if (p.localIp.isNotBlank() && p.localUdpPort > 0) {
                try {
                    InetSocketAddress(InetAddress.getByName(p.localIp), p.localUdpPort)
                } catch (_: Exception) {
                    null
                }
            } else null

            if (existing == null) {
                peers[p.peerId] = PeerRuntime(
                    info = p,
                    publicEndpoint = pubAddr,
                    localEndpoint = locAddr,
                    transportMode = if (p.isSelf) TransportMode.DIRECT else defaultRelayMode
                )
            } else {
                val endpointChanged = existing.publicEndpoint != pubAddr
                existing.info = p
                if (pubAddr != null) existing.publicEndpoint = pubAddr
                if (locAddr != null) existing.localEndpoint = locAddr
                if (endpointChanged && !p.isSelf) {
                    existing.lastPunchSentMs = 0L // Trigger immediate hole punch
                }
            }
        }
        publishStats()
    }

    /**
     * Receives a Tier-3 Binary WebSocket Relay frame from ControlPlaneClient and injects it
     * into the exact same decrypt/TUN/LAN/Ping pipeline as UDP frames.
     */
    fun onWebSocketRelayFrame(rawBytes: ByteArray) {
        if (!running.get()) return
        val frame = WireProtocol.decode(rawBytes, rawBytes.size) ?: return
        if (frame.roomHash != roomHash) return
        handleRelayedOrControlFrame(frame, senderAddr = null, cameViaWss = true)
    }

    /**
     * Called when Host manually inputs or auto-detects a Minecraft LAN port.
     */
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

    /**
     * Called when ConnectivityManager detects Wi-Fi <-> 4G/5G handover.
     * Keeps TUN open so Minecraft TCP sessions survive without disconnect!
     */
    fun onUnderlyingNetworkChanged() {
        if (!running.get()) return
        onLog(LogLevel.WARN, "Phát hiện đổi mạng (Wi-Fi/4G) — đang truy vấn lại STUN & đục lỗ P2P...")
        scope.launch(Dispatchers.IO) {
            lastUdpRegisterAckMs = 0L
            for (runtime in peers.values) {
                if (!runtime.info.isSelf) {
                    runtime.lastDirectSeenMs = 0L
                    runtime.directEndpoint = null
                    runtime.transportMode = TransportMode.RELAY_WSS
                    runtime.lastPunchSentMs = 0L
                }
            }
            sendStunDiscovery()
            sendUdpRegister()
            delay(300)
            sendStunDiscovery()
            sendUdpRegister()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        tunReaderJob?.cancel()
        udpReaderJob?.cancel()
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
    }

    private fun runTunReaderLoop() {
        val buffer = ByteArray(2048)
        while (running.get() && scope.isActive) {
            val readLen = try {
                tunInput.read(buffer)
            } catch (_: Exception) {
                if (running.get()) onLog(LogLevel.WARN, "Luồng đọc TUN đã dừng")
                break
            }
            if (readLen <= 0) continue

            val parsed = Ipv4PacketUtil.parseIpv4(buffer, readLen) ?: continue

            // Branch A: Minecraft Java "Open to LAN" multicast packet intercepted on TUN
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

            // Branch B: Virtual LAN unicast/broadcast packet (10.66.0.0/24)
            if (!Ipv4PacketUtil.isVirtualSubnet(parsed.dstIpInt)) continue

            val dstPeerId = parsed.dstPeerId
            if (dstPeerId == myPeerId || dstPeerId == 0) continue

            // Clamp TCP SYN MSS to 1240 bytes so large Minecraft chunk frames never fragment on 4G/5G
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

    /**
     * 3-Tier Automatic Waterfall:
     *  Tier 1: P2P Direct UDP (lowest ping)
     *  Tier 2: Server UDP Relay 41820 (if UDP relay alive)
     *  Tier 3: WebSocket Binary Relay 443 (100% unblockable across neighbor Wi-Fi / 4G / Render / Cloudflare)
     */
    private fun sendEncryptedDataToPeer(target: PeerRuntime, encryptedPayload: ByteArray) {
        val sock = udpSocket
        val now = SystemClock.elapsedRealtime()
        val directEp = target.directEndpoint

        // Tier 1: P2P Direct UDP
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

        // Tier 2: UDP Relay (when VPS/LAN UDP 41820 is open)
        val udpRelay = relayAddress
        if (sock != null && udpRelay != null && isUdpRelayAlive(now)) {
            if (target.transportMode == TransportMode.DIRECT) {
                target.transportMode = TransportMode.RELAY
                onLog(LogLevel.WARN, "P2P với ${target.info.playerName} gián đoạn -> chuyển sang UDP Relay")
            }
            sendDatagramSafe(sock, relayFrame, udpRelay)
            return
        }

        // Tier 3: Universal WebSocket Binary Relay (Port 443)
        if (target.transportMode != TransportMode.RELAY_WSS) {
            target.transportMode = TransportMode.RELAY_WSS
            onLog(LogLevel.INFO, "Đang truyền qua WSS Relay 443 với ${target.info.playerName} (vẫn tiếp tục đục lỗ P2P ngầm)")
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

            // 1. Check RFC 5389 Google/Cloudflare STUN Binding Response first
            if (StunClient.isStunResponse(packet.data, packet.length)) {
                val stunEp = StunClient.parseBindingResponse(packet.data, packet.length)
                if (stunEp != null) {
                    val label = "${stunEp.publicIp}:${stunEp.publicPort}"
                    if (label != observedPublicEndpoint) {
                        observedPublicEndpoint = label
                        onLog(LogLevel.P2P, "STUN Public NAT của bạn: $label (sẵn sàng đục lỗ P2P toàn cầu)")
                        publishStats()
                    }
                    onStunEndpointDiscovered(stunEp.publicIp, stunEp.publicPort, sock.localPort)
                }
                continue
            }

            // 2. Otherwise decode 12-byte HwightLAN WireProtocol frame
            val frame = WireProtocol.decode(packet.data, packet.length) ?: continue
            if (frame.roomHash != roomHash) continue
            val senderAddr = packet.socketAddress as? InetSocketAddress ?: continue

            when (frame.type) {
                WireProtocol.TYPE_REGISTER_ACK -> {
                    lastUdpRegisterAckMs = SystemClock.elapsedRealtime()
                    try {
                        val json = JSONObject(frame.payload.toString(Charsets.UTF_8))
                        val pubIp = json.optString("publicIp")
                        val pubPort = json.optInt("publicPort")
                        if (pubIp.isNotBlank() && pubPort > 0) {
                            val ep = "$pubIp:$pubPort"
                            if (ep != observedPublicEndpoint) {
                                observedPublicEndpoint = ep
                                onLog(LogLevel.INFO, "Server UDP NAT Endpoint của bạn: $ep")
                                publishStats()
                            }
                        }
                    } catch (_: Exception) {
                    }
                }

                WireProtocol.TYPE_PUNCH -> {
                    val peer = peers[frame.srcPeerId]
                    if (peer != null && !peer.info.isSelf) {
                        val wasDirect = peer.transportMode == TransportMode.DIRECT
                        peer.directEndpoint = senderAddr
                        peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        peer.transportMode = TransportMode.DIRECT
                        if (!wasDirect) {
                            onLog(LogLevel.P2P, "Vượt NAT thành công! P2P trực tiếp với ${peer.info.playerName} (${senderAddr.address.hostAddress}:${senderAddr.port})")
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
                    val wasDirect = peer.transportMode == TransportMode.DIRECT
                    peer.directEndpoint = senderAddr
                    peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                    peer.transportMode = TransportMode.DIRECT
                    if (!wasDirect) {
                        onLog(LogLevel.P2P, "P2P Trực tiếp đã mở với ${peer.info.playerName} (${senderAddr.address.hostAddress}:${senderAddr.port})")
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
                            it.transportMode = TransportMode.DIRECT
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
                        peer.transportMode = TransportMode.DIRECT
                    }
                    cameViaWss && !directAlive -> peer.transportMode = TransportMode.RELAY_WSS
                    isFromUdpRelay && !directAlive -> peer.transportMode = TransportMode.RELAY
                }
            }

            WireProtocol.TYPE_DATA_DIRECT, WireProtocol.TYPE_DATA_RELAY -> {
                if (!cameViaWss && frame.type == WireProtocol.TYPE_DATA_DIRECT && senderAddr != null && !isFromUdpRelay) {
                    peers[frame.srcPeerId]?.let {
                        it.directEndpoint = senderAddr
                        it.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        it.transportMode = TransportMode.DIRECT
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
            delay(2_000L)
            tick += 1
            val sock = udpSocket ?: continue
            val now = SystemClock.elapsedRealtime()

            // Refresh STUN & Server UDP NAT pinhole periodically
            if (tick % 5 == 0) {
                sendUdpRegister()
            }
            if (tick % 10 == 0) {
                sendStunDiscovery()
            }

            // Re-broadcast Host's active Minecraft LAN beacon every 2s for auto-discovery
            activeHostLanBeacon?.let { beacon ->
                if (isHost) {
                    sendLanBeaconToRoom(beacon)
                }
            }

            val udpAlive = isUdpRelayAlive(now)
            for (peer in peers.values) {
                if (peer.info.isSelf) continue

                val directAlive = peer.directEndpoint != null && (now - peer.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS
                if (!directAlive) {
                    peer.transportMode = if (udpAlive) TransportMode.RELAY else TransportMode.RELAY_WSS
                    // Attempt UDP Hole Punching every 4s using STUN public + local endpoints
                    if (now - peer.lastPunchSentMs >= 4_000L) {
                        peer.lastPunchSentMs = now
                        val punch = WireProtocol.encode(
                            type = WireProtocol.TYPE_PUNCH,
                            roomHash = roomHash,
                            srcPeerId = myPeerId,
                            dstPeerId = peer.info.peerId
                        )
                        peer.publicEndpoint?.let { sendDatagramSafe(sock, punch, it) }
                        peer.localEndpoint?.let { sendDatagramSafe(sock, punch, it) }
                    }
                }

                // Measure live RTT Ping over current active tier (Direct UDP / UDP Relay / WSS Relay)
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
                val directTarget = peer.directEndpoint
                val udpRelay = relayAddress
                when {
                    directAlive && directTarget != null -> sendDatagramSafe(sock, pingFrame, directTarget)
                    udpAlive && udpRelay != null -> sendDatagramSafe(sock, pingFrame, udpRelay)
                    else -> sendWsRelayFrame(pingFrame)
                }
            }

            publishStats()
        }
    }

    private fun sendStunDiscovery() {
        val sock = udpSocket ?: return
        val targets = stunAddresses.ifEmpty { StunClient.resolveStunAddresses().also { stunAddresses = it } }
        for (stunAddr in targets) {
            val req = StunClient.buildBindingRequest()
            sendDatagramSafe(sock, req, stunAddr)
        }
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

    private fun isUdpRelayAlive(nowMs: Long): Boolean {
        return lastUdpRegisterAckMs > 0L && (nowMs - lastUdpRegisterAckMs) <= UDP_RELAY_TIMEOUT_MS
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
        private const val DIRECT_TIMEOUT_MS = 8_500L
        private const val UDP_RELAY_TIMEOUT_MS = 25_000L
    }
}
