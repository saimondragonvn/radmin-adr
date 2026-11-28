package com.hwightlan.app.network

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Specialized Minecraft Java Edition "Open to LAN" bridge (224.0.2.60:4445).
 *
 * Host side:
 *  - Primary capture happens inside TunnelEngine when TUN intercepts 224.0.2.60:4445.
 *  - Secondary backup sniffer binds MulticastSocket(4445) on wlan0 (with MulticastLock)
 *    in case an Android OEM sends multicast directly to Wi-Fi bypassing TUN.
 *
 * Client side:
 *  - Synthesizes Layer-3 IPv4+UDP packets with Source IP = Host Virtual IP (10.66.0.1)
 *    so Minecraft Java's LanServerDetector resolves packet.getAddress() -> 10.66.0.1
 *    and connects seamlessly over the virtual LAN tunnel!
 */
object MinecraftLanParser {
    private val MOTD_REGEX = Regex("""\[MOTD](.*?)\[/MOTD]""", RegexOption.DOT_MATCHES_ALL)
    private val AD_REGEX = Regex("""\[AD](\d{1,5})\[/AD]""")

    data class LanBeacon(
        val motd: String,
        val port: Int,
        val rawText: String
    )

    fun parse(payload: ByteArray): LanBeacon? {
        val text = payload.toString(Charsets.UTF_8).trim()
        val portStr = AD_REGEX.find(text)?.groupValues?.getOrNull(1) ?: return null
        val port = portStr.toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        val motd = MOTD_REGEX.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            .ifEmpty { "Minecraft LAN World" }
        return LanBeacon(motd = motd, port = port, rawText = text)
    }

    fun buildPayload(motd: String, port: Int): ByteArray {
        val safeMotd = motd.replace("[/MOTD]", "").trim().ifEmpty { "HwightLAN World" }
        return "[MOTD]$safeMotd[/MOTD][AD]$port[/AD]".toByteArray(Charsets.UTF_8)
    }

    /**
     * Produces raw IPv4+UDP packets to inject into Client's TUN device.
     * 1) Unicast packet (hostVirtualIp -> myVirtualIp:4445): guaranteed delivery to
     *    Minecraft's MulticastSocket(4445) bound on INADDR_ANY even on 4G/5G without Wi-Fi.
     * 2) Multicast packet (hostVirtualIp -> 224.0.2.60:4445): standard multicast delivery.
     */
    fun buildClientTunInjectionPackets(
        hostVirtualIp: String,
        myVirtualIp: String,
        beaconPayload: ByteArray
    ): List<ByteArray> {
        val hostBytes = Ipv4PacketUtil.parseIpToBytes(hostVirtualIp)
        val selfBytes = Ipv4PacketUtil.parseIpToBytes(myVirtualIp)
        val multicastBytes = byteArrayOf(224.toByte(), 0, 2, 60)

        val unicastPkt = Ipv4PacketUtil.buildUdpIpv4Packet(
            srcIp = hostBytes,
            dstIp = selfBytes,
            srcPort = Ipv4PacketUtil.MINECRAFT_LAN_PORT,
            dstPort = Ipv4PacketUtil.MINECRAFT_LAN_PORT,
            payload = beaconPayload
        )
        val multicastPkt = Ipv4PacketUtil.buildUdpIpv4Packet(
            srcIp = hostBytes,
            dstIp = multicastBytes,
            srcPort = Ipv4PacketUtil.MINECRAFT_LAN_PORT,
            dstPort = Ipv4PacketUtil.MINECRAFT_LAN_PORT,
            payload = beaconPayload,
            ttl = 1
        )
        return listOf(unicastPkt, multicastPkt)
    }
}

/**
 * Backup Wi-Fi multicast listener active only on the Host device to catch Minecraft
 * "Open to LAN" broadcasts if the device routes multicast outside TUN.
 */
class HostLanMulticastSniffer(
    private val context: Context,
    private val onBeaconCaptured: (MinecraftLanParser.LanBeacon, ByteArray) -> Unit,
    private val onLog: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var multicastSocket: MulticastSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({
            try {
                val wifiMgr = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiMgr?.createMulticastLock("HwightLAN-MC-Sniffer")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }

                val group = InetAddress.getByName("224.0.2.60")
                val sock = MulticastSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1500
                    bind(InetSocketAddress(Ipv4PacketUtil.MINECRAFT_LAN_PORT))
                    @Suppress("DEPRECATION")
                    joinGroup(group)
                }
                multicastSocket = sock
                onLog("Đang lắng nghe Minecraft Open-to-LAN (224.0.2.60:4445)")

                val buf = ByteArray(1024)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get()) {
                    try {
                        sock.receive(pkt)
                        // Ignore packets originating from virtual 10.66.0.x subnet to avoid echoes
                        val srcHost = pkt.address?.hostAddress.orEmpty()
                        if (srcHost.startsWith("10.66.0.")) continue

                        val data = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                        val parsed = MinecraftLanParser.parse(data) ?: continue
                        onBeaconCaptured(parsed, data)
                    } catch (_: SocketTimeoutException) {
                        // Normal poll tick
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    onLog("Multicast Wi-Fi sniffer không khả dụng (${e.message}), dùng TUN interceptor")
                }
            } finally {
                closeResources()
            }
        }, "HwightLAN-MC-Sniffer").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        closeResources()
        workerThread?.interrupt()
        workerThread = null
    }

    private fun closeResources() {
        try {
            multicastSocket?.close()
        } catch (_: Exception) {
        }
        multicastSocket = null
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }
}
