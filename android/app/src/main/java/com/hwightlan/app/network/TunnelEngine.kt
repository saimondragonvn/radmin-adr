package com.hwightlan.app.network

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.hwightlan.app.model.LanWorldInfo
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
 * Core Layer-3 TUN <-> Protected UDP Data Plane Engine.
 *
 * Handles:
 *  - Reading raw IPv4 packets from Android TUN interface (tun0)
 *  - TCP SYN MSS Clamping (1240 bytes) to avoid 4G/5G fragmentation
 *  - AES-256-GCM encryption/decryption per room
 *  - Dual-path NAT Traversal: UDP Hole Punching (P2P Direct) with instant zero-drop UDP Relay fallback
 *  - Real-time 2s RTT Ping/Pong telemetry per peer
 *  - Minecraft Java Open-to-LAN (224.0.2.60:4445) interception & forged-source Client TUN injection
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
                val resolved = InetAddress.getByName(serverHost)
                relayAddress = InetSocketAddress(resolved, serverUdpPort)

                val sock = DatagramSocket().apply {
                    receiveBufferSize = 512 * 1024
                    sendBufferSize = 512 * 1024
                }
                val protected = vpnService.protect(sock)
                if (!protected) {
                    onLog(LogLevel.WARN, "VpnService.protect() trả về false (đã có addDisallowedApplication bảo vệ)")
                }
                udpSocket = sock
                onLog(LogLevel.INFO, "UDP Tunnel mở trên cổng cục bộ :${sock.localPort} -> Relay $serverHost:$serverUdpPort")

                sendUdpRegister()

                tunReaderJob = scope.launch(Dispatchers.IO) { runTunReaderLoop() }
                udpReaderJob = scope.launch(Dispatchers.IO) { runUdpReaderLoop(sock) }
                maintenanceJob = scope.launch(Dispatchers.IO) { runMaintenanceLoop() }
            } catch (e: Exception) {
                onLog(LogLevel.ERROR, "Không thể khởi chạy UDP Tunnel: ${e.message}")
            }
        }
    }

    fun updatePeers(peerList: List<PeerInfo>) {
        val activeIds = peerList.map { it.peerId }.toSet()
        peers.keys.filter { it !in activeIds }.forEach { peers.remove(it) }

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
                    transportMode = if (p.isSelf) TransportMode.DIRECT else TransportMode.RELAY
                )
            } else {
                val endpointChanged = existing.publicEndpoint != pubAddr
                existing.info = p
                if (pubAddr != null) existing.publicEndpoint = pubAddr
                if (locAddr != null) existing.localEndpoint = locAddr
                if (endpointChanged && !p.isSelf) {
                    existing.lastPunchSentMs = 0L // Trigger immediate re-punch
                }
            }
        }
        publishStats()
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
        onLog(LogLevel.WARN, "Phát hiện đổi mạng (Wi-Fi/4G) — đang đăng ký lại NAT & đục lỗ P2P...")
        scope.launch(Dispatchers.IO) {
            for (runtime in peers.values) {
                if (!runtime.info.isSelf) {
                    runtime.lastDirectSeenMs = 0L
                    runtime.directEndpoint = null
                    runtime.transportMode = TransportMode.RELAY
                    runtime.lastPunchSentMs = 0L
                }
            }
            sendUdpRegister()
            delay(250)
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

    private fun sendEncryptedDataToPeer(target: PeerRuntime, encryptedPayload: ByteArray) {
        val sock = udpSocket ?: return
        val now = SystemClock.elapsedRealtime()
        val directEp = target.directEndpoint
        if (directEp != null && (now - target.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS) {
            val frame = WireProtocol.encode(
                type = WireProtocol.TYPE_DATA_DIRECT,
                roomHash = roomHash,
                srcPeerId = myPeerId,
                dstPeerId = target.info.peerId,
                payload = encryptedPayload,
                flags = WireProtocol.FLAG_ENCRYPTED
            )
            sendDatagramSafe(sock, frame, directEp)
        } else {
            val relay = relayAddress ?: return
            if (target.transportMode == TransportMode.DIRECT) {
                target.transportMode = TransportMode.RELAY
                onLog(LogLevel.WARN, "P2P với ${target.info.playerName} gián đoạn -> tự động chuyển sang UDP Relay")
            }
            val frame = WireProtocol.encode(
                type = WireProtocol.TYPE_DATA_RELAY,
                roomHash = roomHash,
                srcPeerId = myPeerId,
                dstPeerId = target.info.peerId,
                payload = encryptedPayload,
                flags = WireProtocol.FLAG_ENCRYPTED
            )
            sendDatagramSafe(sock, frame, relay)
        }
    }

    private fun sendLanBeaconToRoom(beaconPayload: ByteArray) {
        val sock = udpSocket ?: return
        val encrypted = crypto.encrypt(beaconPayload)
        val now = SystemClock.elapsedRealtime()

        var sentViaRelayBroadcast = false
        for (target in peers.values) {
            if (target.info.isSelf) continue
            val directEp = target.directEndpoint
            if (directEp != null && (now - target.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS) {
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
                val relay = relayAddress ?: continue
                val frame = WireProtocol.encode(
                    type = WireProtocol.TYPE_LAN_BEACON,
                    roomHash = roomHash,
                    srcPeerId = myPeerId,
                    dstPeerId = WireProtocol.BROADCAST_PEER_ID,
                    payload = encrypted,
                    flags = WireProtocol.FLAG_ENCRYPTED
                )
                sendDatagramSafe(sock, frame, relay)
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

            val frame = WireProtocol.decode(packet.data, packet.length) ?: continue
            if (frame.roomHash != roomHash) continue
            val senderAddr = packet.socketAddress as? InetSocketAddress ?: continue

            when (frame.type) {
                WireProtocol.TYPE_REGISTER_ACK -> {
                    try {
                        val json = JSONObject(frame.payload.toString(Charsets.UTF_8))
                        val pubIp = json.optString("publicIp")
                        val pubPort = json.optInt("publicPort")
                        if (pubIp.isNotBlank() && pubPort > 0) {
                            val ep = "$pubIp:$pubPort"
                            if (ep != observedPublicEndpoint) {
                                observedPublicEndpoint = ep
                                onLog(LogLevel.INFO, "NAT Public Endpoint của bạn: $ep")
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
                    // Immediately echo PUNCH_ACK to the exact source address to confirm bidirectional hole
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

                WireProtocol.TYPE_PING -> {
                    val isFromRelay = isRelayAddress(senderAddr)
                    val pong = WireProtocol.encode(
                        type = WireProtocol.TYPE_PONG,
                        roomHash = roomHash,
                        srcPeerId = myPeerId,
                        dstPeerId = frame.srcPeerId,
                        payload = frame.payload
                    )
                    if (isFromRelay) {
                        relayAddress?.let { sendDatagramSafe(sock, pong, it) }
                    } else {
                        peers[frame.srcPeerId]?.let {
                            it.directEndpoint = senderAddr
                            it.lastDirectSeenMs = SystemClock.elapsedRealtime()
                            it.transportMode = TransportMode.DIRECT
                        }
                        sendDatagramSafe(sock, pong, senderAddr)
                    }
                }

                WireProtocol.TYPE_PONG -> {
                    val peer = peers[frame.srcPeerId] ?: continue
                    val seq = Ipv4PacketUtil.decodeInt64BE(frame.payload, 0)
                    if (seq == peer.lastPingSeq && peer.lastPingSentNs > 0L) {
                        val rttMs = ((System.nanoTime() - peer.lastPingSentNs) / 1_000_000L).toInt().coerceIn(1, 9999)
                        peer.pingMs = rttMs
                    }
                    if (!isRelayAddress(senderAddr)) {
                        peer.directEndpoint = senderAddr
                        peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        peer.transportMode = TransportMode.DIRECT
                    } else if (SystemClock.elapsedRealtime() - peer.lastDirectSeenMs > DIRECT_TIMEOUT_MS) {
                        peer.transportMode = TransportMode.RELAY
                    }
                }

                WireProtocol.TYPE_DATA_DIRECT, WireProtocol.TYPE_DATA_RELAY -> {
                    if (frame.type == WireProtocol.TYPE_DATA_DIRECT && !isRelayAddress(senderAddr)) {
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
                    } ?: continue

                    if (Ipv4PacketUtil.parseIpv4(rawIpPacket, rawIpPacket.size) != null) {
                        writePacketToTun(rawIpPacket)
                        rxPackets.incrementAndGet()
                    }
                }

                WireProtocol.TYPE_LAN_BEACON -> {
                    if (frame.srcPeerId == myPeerId) continue
                    val rawBeacon = if (frame.isEncrypted) {
                        crypto.decrypt(frame.payload)
                    } else {
                        frame.payload
                    } ?: continue

                    val parsedBeacon = MinecraftLanParser.parse(rawBeacon) ?: continue
                    val hostIp = "10.66.0.${frame.srcPeerId}"
                    onClientMinecraftLanReceived(frame.srcPeerId, hostIp, parsedBeacon.port, parsedBeacon.motd)

                    // Inject raw IPv4/UDP packets into Client TUN with forged Host virtual source IP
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
    }

    private suspend fun runMaintenanceLoop() {
        var tick = 0
        while (running.get() && scope.isActive) {
            delay(2_000L)
            tick += 1
            val sock = udpSocket ?: continue
            val now = SystemClock.elapsedRealtime()

            // Refresh NAT mapping with server every 10 seconds
            if (tick % 5 == 0) {
                sendUdpRegister()
            }

            // Re-broadcast Host's active Minecraft LAN beacon every 2s for auto-discovery
            activeHostLanBeacon?.let { beacon ->
                if (isHost) {
                    sendLanBeaconToRoom(beacon)
                }
            }

            for (peer in peers.values) {
                if (peer.info.isSelf) continue

                val directAlive = peer.directEndpoint != null && (now - peer.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS
                if (!directAlive) {
                    peer.transportMode = TransportMode.RELAY
                    // Attempt UDP Hole Punching every 4s until direct P2P opens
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

                // Measure live RTT Ping over current active path (Direct or Relay)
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
                val targetEndpoint = if (directAlive) peer.directEndpoint else relayAddress
                if (targetEndpoint != null) {
                    sendDatagramSafe(sock, pingFrame, targetEndpoint)
                }
            }

            publishStats()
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
    }
}
