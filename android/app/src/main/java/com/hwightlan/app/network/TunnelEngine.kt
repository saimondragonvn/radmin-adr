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
import kotlin.math.abs

/**
 * Ultra-Low-Latency Gaming Layer-3 TUN <-> 3-Tier Encrypted Data Plane Engine.
 *
 * Pro Gaming Anti-Lag Stack:
 *  1) Zero-Allocation Hot Path (reusable TX/RX buffers + RoomCrypto.encryptInto/decryptInto)
 *  2) Anti-Bufferbloat UDP Buffers (64KB TX / 192KB RX) to stop chunk bursts queuing 300-500ms
 *  3) Dedicated Urgent-Priority OS Threads (THREAD_PRIORITY_URGENT_DISPLAY = -8)
 *  4) Off-Thread UI/Notification Stats Dispatch (zero Binder IPC stalls on UDP/TUN threads!)
 *  5) 150ms Anti-Sleep Wi-Fi Micro-Pulse (80 B/s) defeating Xiaomi/Oppo/Samsung DTIM sleep
 *  6) Dual-Path IPv6 vs IPv4 Lowest-RTT Racer + Jitter Telemetry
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
        @Volatile var jitterMs: Int? = null,
        @Volatile var directRttMs: Int = Int.MAX_VALUE,
        @Volatile var probeAltSentNs: Long = 0L,
        @Volatile var probeAltSeq: Long = 0L,
        @Volatile var transportMode: TransportMode = TransportMode.CONNECTING
    )

    private val running = AtomicBoolean(false)
    private val statsDispatchPending = AtomicBoolean(false)
    private val roomHash = WireProtocol.computeRoomHash(roomCode)
    private val crypto = RoomCrypto(sessionKeyBase64, myPeerId)

    private val tunInput = FileInputStream(tunFd.fileDescriptor)
    private val tunOutput = FileOutputStream(tunFd.fileDescriptor)
    private val tunWriteLock = Any()

    @Volatile
    private var gamingTurboEnabled: Boolean = true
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
    private var wifiPacerJob: Job? = null

    fun setGamingTurboEnabled(enabled: Boolean) {
        gamingTurboEnabled = enabled
        onLog(
            LogLevel.INFO,
            if (enabled) "Bật Gaming Giảm Ping: Anti-Sleep 150ms (80 B/s) + Anti-Bufferbloat 64KB"
            else "Tắt nhịp giữ sóng 150ms (chế độ tiết kiệm pin)"
        )
    }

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

                // Anti-Bufferbloat UDP socket sizing (64KB TX prevents chunk queues stalling Ping 300-500ms!)
                val sock = DatagramSocket().apply {
                    sendBufferSize = 64 * 1024
                    receiveBufferSize = 192 * 1024
                    try {
                        trafficClass = 0xB8 // DSCP EF (WMM AC_VO highest real-time Wi-Fi QoS priority)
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
                onLog(LogLevel.INFO, "Gaming Turbo :${sock.localPort} (Zero-Alloc + Anti-Bufferbloat 64KB + DSCP-EF$ipv6Hint)")

                if (localGlobalIpv6.isNotBlank()) {
                    observedPublicEndpoint = "[$localGlobalIpv6]:${sock.localPort}"
                    onStunEndpointDiscovered("", 0, localGlobalIpv6, sock.localPort, sock.localPort)
                }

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
                wifiPacerJob = scope.launch(Dispatchers.IO) { runAntiSleepWifiPacerLoop() }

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
        scheduleStatsPublish()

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
        handleRelayedOrControlFrame(
            type = frame.type,
            flags = frame.flags,
            srcPeerId = frame.srcPeerId,
            payloadBuf = frame.payload,
            payloadOffset = 0,
            payloadLen = frame.payload.size,
            senderAddr = null,
            cameViaWss = true,
            decryptScratch = ByteArray(2048)
        )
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
                    runtime.directRttMs = Int.MAX_VALUE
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
        wifiPacerJob?.cancel()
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

    /**
     * Zero-Allocation TUN Read Hot Path.
     * Reuses a single [tunReadBuf], [txFrameBuf], and [txDatagram] across millions of packets!
     */
    private fun runTunReaderLoop() {
        val tunReadBuf = ByteArray(2048)
        val txFrameBuf = ByteArray(2048)
        val txDatagram = DatagramPacket(txFrameBuf, 0)

        while (running.get()) {
            val readLen = try {
                tunInput.read(tunReadBuf)
            } catch (_: Exception) {
                if (running.get()) onLog(LogLevel.WARN, "Luồng đọc TUN đã dừng")
                break
            }
            if (readLen <= 0) continue

            val parsed = Ipv4PacketUtil.parseIpv4(tunReadBuf, readLen) ?: continue

            if (Ipv4PacketUtil.isMinecraftMulticast(parsed.dstIpInt) &&
                parsed.protocol == Ipv4PacketUtil.PROTO_UDP &&
                parsed.dstPort == Ipv4PacketUtil.MINECRAFT_LAN_PORT
            ) {
                val udpPayload = Ipv4PacketUtil.extractUdpPayload(tunReadBuf, parsed) ?: continue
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
                Ipv4PacketUtil.clampTcpSynMss(tunReadBuf, parsed, maxMss = 1240)
            }

            // Encrypt directly into txFrameBuf at offset 12 (leaving room for 12-byte Wire Header!)
            val encryptedLen = crypto.encryptInto(
                plaintext = tunReadBuf,
                srcOffset = 0,
                srcLength = parsed.totalLength,
                dest = txFrameBuf,
                destOffset = WireProtocol.HEADER_SIZE
            )
            val totalFrameLen = WireProtocol.HEADER_SIZE + encryptedLen

            if (dstPeerId == WireProtocol.BROADCAST_PEER_ID) {
                for (target in peers.values) {
                    if (target.info.isSelf) continue
                    sendPreparedFrameToPeer(target, txFrameBuf, encryptedLen, totalFrameLen, txDatagram)
                }
            } else {
                val target = peers[dstPeerId] ?: continue
                sendPreparedFrameToPeer(target, txFrameBuf, encryptedLen, totalFrameLen, txDatagram)
            }
            txPackets.incrementAndGet()
        }
    }

    private fun writeHeaderInPlace(buf: ByteArray, type: Byte, flags: Byte, dstPeerId: Int, payloadLen: Int) {
        buf[0] = WireProtocol.MAGIC_0
        buf[1] = WireProtocol.MAGIC_1
        buf[2] = type
        buf[3] = flags
        buf[4] = ((roomHash ushr 24) and 0xFF).toByte()
        buf[5] = ((roomHash ushr 16) and 0xFF).toByte()
        buf[6] = ((roomHash ushr 8) and 0xFF).toByte()
        buf[7] = (roomHash and 0xFF).toByte()
        buf[8] = (myPeerId and 0xFF).toByte()
        buf[9] = (dstPeerId and 0xFF).toByte()
        buf[10] = ((payloadLen ushr 8) and 0xFF).toByte()
        buf[11] = (payloadLen and 0xFF).toByte()
    }

    private fun sendPreparedFrameToPeer(
        target: PeerRuntime,
        txFrameBuf: ByteArray,
        payloadLen: Int,
        totalFrameLen: Int,
        reusableDatagram: DatagramPacket
    ) {
        val sock = udpSocket
        val now = SystemClock.elapsedRealtime()
        val directEp = target.directEndpoint

        // Tier 1: P2P Direct UDP (Zero allocation!)
        if (sock != null && directEp != null && (now - target.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS) {
            writeHeaderInPlace(txFrameBuf, WireProtocol.TYPE_DATA_DIRECT, WireProtocol.FLAG_ENCRYPTED, target.info.peerId, payloadLen)
            try {
                reusableDatagram.setData(txFrameBuf, 0, totalFrameLen)
                reusableDatagram.socketAddress = directEp
                sock.send(reusableDatagram)
            } catch (_: Exception) {
            }
            return
        }

        writeHeaderInPlace(txFrameBuf, WireProtocol.TYPE_DATA_RELAY, WireProtocol.FLAG_ENCRYPTED, target.info.peerId, payloadLen)

        // Tier 2: UDP Relay 41820
        val udpRelay = relayAddress
        if (sock != null && udpRelay != null && isUdpRelayAlive(now)) {
            if (isDirectMode(target.transportMode)) {
                target.transportMode = TransportMode.RELAY
                onLog(LogLevel.WARN, "P2P với ${target.info.playerName} gián đoạn -> chuyển UDP Relay")
            }
            try {
                reusableDatagram.setData(txFrameBuf, 0, totalFrameLen)
                reusableDatagram.socketAddress = udpRelay
                sock.send(reusableDatagram)
            } catch (_: Exception) {
            }
            return
        }

        // Tier 3: Universal WebSocket Binary Relay 443
        if (target.transportMode != TransportMode.RELAY_WSS) {
            target.transportMode = TransportMode.RELAY_WSS
            onLog(LogLevel.INFO, "Tạm chạy WSS Relay 443 với ${target.info.playerName} (đang đục lỗ P2P ngầm)")
        }
        sendWsRelayFrame(txFrameBuf.copyOf(totalFrameLen))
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

    /**
     * Zero-Allocation UDP Receive Hot Path.
     * Reuses [recvBuf] and [decryptBuf] with zero Binder IPC on this thread!
     */
    private fun runUdpReaderLoop(sock: DatagramSocket) {
        val recvBuf = ByteArray(2560)
        val decryptBuf = ByteArray(2048)
        val packet = DatagramPacket(recvBuf, recvBuf.size)

        while (running.get() && !sock.isClosed) {
            try {
                packet.setData(recvBuf, 0, recvBuf.size)
                sock.receive(packet)
            } catch (_: SocketException) {
                break
            } catch (_: Exception) {
                continue
            }

            val pktLen = packet.length

            if (StunClient.isStunResponse(recvBuf, pktLen)) {
                val stunEp = StunClient.parseBindingResponse(recvBuf, pktLen)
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
                        scheduleStatsPublish()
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

            // Inline 12-byte header decode (zero allocation!)
            if (pktLen < WireProtocol.HEADER_SIZE) continue
            if (recvBuf[0] != WireProtocol.MAGIC_0 || recvBuf[1] != WireProtocol.MAGIC_1) continue
            val pktRoomHash = ((recvBuf[4].toInt() and 0xFF) shl 24) or
                ((recvBuf[5].toInt() and 0xFF) shl 16) or
                ((recvBuf[6].toInt() and 0xFF) shl 8) or
                (recvBuf[7].toInt() and 0xFF)
            if (pktRoomHash != roomHash) continue

            val type = recvBuf[2]
            val flags = recvBuf[3]
            val srcPeerId = recvBuf[8].toInt() and 0xFF
            val payloadLen = ((recvBuf[10].toInt() and 0xFF) shl 8) or (recvBuf[11].toInt() and 0xFF)
            if (WireProtocol.HEADER_SIZE + payloadLen > pktLen) continue

            val senderAddr = packet.socketAddress as? InetSocketAddress ?: continue

            when (type) {
                WireProtocol.TYPE_KEEPALIVE -> {
                    // Ultra-fast 12-byte anti-sleep Wi-Fi micro-pulse (refreshes direct timestamp in ~2ns)
                    val peer = peers[srcPeerId]
                    if (peer != null && !peer.info.isSelf && !isRelayAddress(senderAddr)) {
                        if (peer.directEndpoint == null) {
                            peer.directEndpoint = senderAddr
                            peer.transportMode = directModeFor(senderAddr)
                        }
                        if (peer.directEndpoint == senderAddr) {
                            peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        }
                    }
                }

                WireProtocol.TYPE_REGISTER_ACK -> {
                    lastUdpRegisterAckMs = SystemClock.elapsedRealtime()
                }

                WireProtocol.TYPE_PUNCH -> {
                    val peer = peers[srcPeerId]
                    if (peer != null && !peer.info.isSelf) {
                        val wasDirect = isDirectMode(peer.transportMode)
                        val mode = directModeFor(senderAddr)
                        if (peer.directEndpoint == null || !wasDirect) {
                            peer.directEndpoint = senderAddr
                            peer.transportMode = mode
                        }
                        peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        if (!wasDirect) {
                            onLog(LogLevel.P2P, "Vượt NAT thành công! ${mode.label} với ${peer.info.playerName} (${senderAddr.address.hostAddress}:${senderAddr.port})")
                            scheduleStatsPublish()
                        }
                    }
                    val ack = WireProtocol.encode(
                        type = WireProtocol.TYPE_PUNCH_ACK,
                        roomHash = roomHash,
                        srcPeerId = myPeerId,
                        dstPeerId = srcPeerId
                    )
                    sendDatagramSafe(sock, ack, senderAddr)
                }

                WireProtocol.TYPE_PUNCH_ACK -> {
                    val peer = peers[srcPeerId] ?: continue
                    val wasDirect = isDirectMode(peer.transportMode)
                    val mode = directModeFor(senderAddr)
                    if (peer.directEndpoint == null || !wasDirect) {
                        peer.directEndpoint = senderAddr
                        peer.transportMode = mode
                    }
                    peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                    if (!wasDirect) {
                        onLog(LogLevel.P2P, "${mode.label} đã mở với ${peer.info.playerName} (${senderAddr.address.hostAddress}:${senderAddr.port})")
                        scheduleStatsPublish()
                    }
                }

                else -> handleRelayedOrControlFrame(
                    type = type,
                    flags = flags,
                    srcPeerId = srcPeerId,
                    payloadBuf = recvBuf,
                    payloadOffset = WireProtocol.HEADER_SIZE,
                    payloadLen = payloadLen,
                    senderAddr = senderAddr,
                    cameViaWss = false,
                    decryptScratch = decryptBuf
                )
            }
        }
    }

    private fun handleRelayedOrControlFrame(
        type: Byte,
        flags: Byte,
        srcPeerId: Int,
        payloadBuf: ByteArray,
        payloadOffset: Int,
        payloadLen: Int,
        senderAddr: InetSocketAddress?,
        cameViaWss: Boolean,
        decryptScratch: ByteArray
    ) {
        val sock = udpSocket
        val isFromUdpRelay = !cameViaWss && senderAddr != null && isRelayAddress(senderAddr)
        val isEncrypted = (flags.toInt() and WireProtocol.FLAG_ENCRYPTED.toInt()) != 0

        when (type) {
            WireProtocol.TYPE_PING -> {
                val pingPayload = payloadBuf.copyOfRange(payloadOffset, payloadOffset + payloadLen)
                val pong = WireProtocol.encode(
                    type = WireProtocol.TYPE_PONG,
                    roomHash = roomHash,
                    srcPeerId = myPeerId,
                    dstPeerId = srcPeerId,
                    payload = pingPayload
                )
                when {
                    cameViaWss -> sendWsRelayFrame(pong)
                    isFromUdpRelay -> relayAddress?.let { if (sock != null) sendDatagramSafe(sock, pong, it) }
                    senderAddr != null && sock != null -> {
                        peers[srcPeerId]?.let {
                            if (it.directEndpoint == null) {
                                it.directEndpoint = senderAddr
                                it.transportMode = directModeFor(senderAddr)
                            }
                            if (it.directEndpoint == senderAddr) {
                                it.lastDirectSeenMs = SystemClock.elapsedRealtime()
                            }
                        }
                        sendDatagramSafe(sock, pong, senderAddr)
                    }
                }
            }

            WireProtocol.TYPE_PONG -> {
                val peer = peers[srcPeerId] ?: return
                if (payloadLen < 8) return
                val seq = Ipv4PacketUtil.decodeInt64BE(payloadBuf, payloadOffset)

                // Branch A: Dual-Path Alternate Route Race (IPv6 vs IPv4 Lowest-RTT Winner!)
                if (seq == peer.probeAltSeq && peer.probeAltSentNs > 0L && senderAddr != null && !cameViaWss && !isFromUdpRelay) {
                    val altRttMs = ((System.nanoTime() - peer.probeAltSentNs) / 1_000_000L).toInt().coerceIn(1, 9999)
                    if (altRttMs + 8 < peer.directRttMs) {
                        val oldMode = peer.transportMode
                        val newMode = directModeFor(senderAddr)
                        peer.directEndpoint = senderAddr
                        peer.directRttMs = altRttMs
                        peer.pingMs = altRttMs
                        peer.transportMode = newMode
                        peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        onLog(LogLevel.P2P, "Tối ưu đường truyền: chuyển ${oldMode.label} -> ${newMode.label} (${altRttMs}ms nhanh hơn!)")
                        scheduleStatsPublish()
                    }
                    return
                }

                // Branch B: Primary active-path RTT & Jitter measurement
                if (seq == peer.lastPingSeq && peer.lastPingSentNs > 0L) {
                    val rttMs = ((System.nanoTime() - peer.lastPingSentNs) / 1_000_000L).toInt().coerceIn(1, 9999)
                    val prevPing = peer.pingMs
                    peer.pingMs = rttMs
                    if (prevPing != null) {
                        val delta = abs(rttMs - prevPing)
                        val prevJitter = peer.jitterMs ?: delta
                        peer.jitterMs = ((prevJitter * 3 + delta) / 4)
                    }
                    if (!cameViaWss && !isFromUdpRelay && senderAddr != null) {
                        peer.directRttMs = rttMs
                    }
                }
                val directAlive = (SystemClock.elapsedRealtime() - peer.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS
                when {
                    !cameViaWss && !isFromUdpRelay && senderAddr != null -> {
                        if (peer.directEndpoint == null) peer.directEndpoint = senderAddr
                        peer.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        peer.transportMode = directModeFor(peer.directEndpoint ?: senderAddr)
                    }
                    cameViaWss && !directAlive -> peer.transportMode = TransportMode.RELAY_WSS
                    isFromUdpRelay && !directAlive -> peer.transportMode = TransportMode.RELAY
                }
                scheduleStatsPublish()
            }

            WireProtocol.TYPE_DATA_DIRECT, WireProtocol.TYPE_DATA_RELAY -> {
                if (!cameViaWss && type == WireProtocol.TYPE_DATA_DIRECT && senderAddr != null && !isFromUdpRelay) {
                    peers[srcPeerId]?.let {
                        if (it.directEndpoint == null) it.directEndpoint = senderAddr
                        it.lastDirectSeenMs = SystemClock.elapsedRealtime()
                        it.transportMode = directModeFor(it.directEndpoint ?: senderAddr)
                    }
                }

                val plainLen = if (isEncrypted) {
                    crypto.decryptInto(payloadBuf, payloadOffset, payloadLen, decryptScratch, 0)
                } else {
                    if (payloadLen > decryptScratch.size) return
                    System.arraycopy(payloadBuf, payloadOffset, decryptScratch, 0, payloadLen)
                    payloadLen
                }
                if (plainLen < 20) return

                if (Ipv4PacketUtil.parseIpv4(decryptScratch, plainLen) != null) {
                    writePacketToTun(decryptScratch, plainLen)
                    rxPackets.incrementAndGet()
                }
            }

            WireProtocol.TYPE_LAN_BEACON -> {
                if (srcPeerId == myPeerId) return
                val rawBeacon = if (isEncrypted) {
                    val plainLen = crypto.decryptInto(payloadBuf, payloadOffset, payloadLen, decryptScratch, 0)
                    if (plainLen <= 0) return
                    decryptScratch.copyOf(plainLen)
                } else {
                    payloadBuf.copyOfRange(payloadOffset, payloadOffset + payloadLen)
                }

                val parsedBeacon = MinecraftLanParser.parse(rawBeacon) ?: return
                val hostIp = "10.66.0.$srcPeerId"
                onClientMinecraftLanReceived(srcPeerId, hostIp, parsedBeacon.port, parsedBeacon.motd)

                val injectedPackets = MinecraftLanParser.buildClientTunInjectionPackets(
                    hostVirtualIp = hostIp,
                    myVirtualIp = myVirtualIp,
                    beaconPayload = rawBeacon
                )
                for (pkt in injectedPackets) {
                    writePacketToTun(pkt, pkt.size)
                }
            }
        }
    }

    /**
     * Anti-Sleep Wi-Fi Micro-Pacer (150ms interval, 12-byte UDP packet = ~80 B/s).
     * Physically prevents Xiaomi MIUI/HyperOS, Oppo ColorOS, Vivo, and Samsung Wi-Fi radios
     * from dropping into 802.11 PSM DTIM sleep (which causes 300-500ms ping spikes).
     */
    private suspend fun runAntiSleepWifiPacerLoop() {
        val pulseBuf = ByteArray(WireProtocol.HEADER_SIZE)
        val pulsePkt = DatagramPacket(pulseBuf, WireProtocol.HEADER_SIZE)

        while (running.get() && scope.isActive) {
            delay(150L)
            if (!gamingTurboEnabled) continue
            val sock = udpSocket ?: continue
            val now = SystemClock.elapsedRealtime()

            for (peer in peers.values) {
                if (peer.info.isSelf) continue
                val directEp = peer.directEndpoint
                if (directEp != null && (now - peer.lastDirectSeenMs) <= DIRECT_TIMEOUT_MS) {
                    writeHeaderInPlace(pulseBuf, WireProtocol.TYPE_KEEPALIVE, WireProtocol.FLAG_NONE, peer.info.peerId, 0)
                    try {
                        pulsePkt.socketAddress = directEp
                        sock.send(pulsePkt)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private suspend fun runMaintenanceLoop() {
        var tick = 0
        while (running.get() && scope.isActive) {
            delay(1_000L)
            tick += 1
            val sock = udpSocket ?: continue
            val now = SystemClock.elapsedRealtime()

            if (tick % 12 == 0) {
                sendUdpRegister()
            }
            if (tick % 24 == 0) {
                sendDualStackStunDiscovery()
            }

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
                    if (tick % 4 == 0) {
                        val keepalive = WireProtocol.encode(
                            type = WireProtocol.TYPE_PUNCH,
                            roomHash = roomHash,
                            srcPeerId = myPeerId,
                            dstPeerId = peer.info.peerId
                        )
                        sendDatagramSafe(sock, keepalive, activeDirectEp)
                    }

                    // Dual-Path IPv6 vs IPv4 Lowest-RTT Racer every 8s: probe alternate endpoint!
                    if (tick % 8 == 0) {
                        val altEndpoint = if (activeDirectEp.address is Inet6Address) {
                            peer.publicEndpoint ?: peer.localEndpoint
                        } else {
                            peer.publicIpv6Endpoint
                        }
                        if (altEndpoint != null && altEndpoint != activeDirectEp) {
                            val altSeq = pingSeqGenerator.getAndIncrement()
                            peer.probeAltSeq = altSeq
                            peer.probeAltSentNs = System.nanoTime()
                            val altPing = WireProtocol.encode(
                                type = WireProtocol.TYPE_PING,
                                roomHash = roomHash,
                                srcPeerId = myPeerId,
                                dstPeerId = peer.info.peerId,
                                payload = Ipv4PacketUtil.encodeInt64BE(altSeq)
                            )
                            sendDatagramSafe(sock, altPing, altEndpoint)
                        }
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
                scheduleStatsPublish()
            }
        }
    }

    /**
     * Dispatches UI & Foreground Notification updates off the real-time UDP/TUN packet threads
     * so Binder IPC / Compose recomposition never adds latency jitter!
     */
    private fun scheduleStatsPublish() {
        if (!statsDispatchPending.compareAndSet(false, true)) return
        scope.launch(Dispatchers.Default) {
            statsDispatchPending.set(false)
            val snapshot = peers.values
                .sortedBy { it.info.peerId }
                .map { rt ->
                    rt.info.copy(
                        pingMs = if (rt.info.isSelf) 0 else rt.pingMs,
                        jitterMs = if (rt.info.isSelf) 0 else rt.jitterMs,
                        transportMode = if (rt.info.isSelf) TransportMode.DIRECT else rt.transportMode
                    )
                }
            onStatsUpdate(snapshot, txPackets.get(), rxPackets.get(), observedPublicEndpoint)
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

    private fun writePacketToTun(packet: ByteArray, length: Int) {
        synchronized(tunWriteLock) {
            try {
                tunOutput.write(packet, 0, length)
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

    companion object {
        private const val DIRECT_TIMEOUT_MS = 10_000L
        private const val UDP_RELAY_TIMEOUT_MS = 25_000L
        private val PORT_STRIDE_OFFSETS = intArrayOf(-2, -1, 1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 20)
    }
}
