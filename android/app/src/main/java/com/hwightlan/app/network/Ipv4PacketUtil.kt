package com.hwightlan.app.network

import java.nio.ByteBuffer

/**
 * Pure-Kotlin Layer-3 IPv4 / TCP / UDP packet parser, RFC 1071 checksum engine,
 * TCP SYN MSS clamper (preventing 4G/5G fragmentation), and raw IPv4+UDP packet synthesizer.
 */
object Ipv4PacketUtil {
    const val PROTO_ICMP = 1
    const val PROTO_TCP = 6
    const val PROTO_UDP = 17

    // Virtual LAN subnet: 10.66.0.0/24 -> 0x0A4200xx
    private const val VIRTUAL_SUBNET_PREFIX_24 = 0x0A4200
    // Minecraft Java "Open to LAN" multicast IP: 224.0.2.60 -> 0xE000023C
    const val MINECRAFT_MULTICAST_IP_INT = 0xE000023C.toInt()
    const val MINECRAFT_LAN_PORT = 4445

    data class ParsedIpv4(
        val ihl: Int,
        val totalLength: Int,
        val protocol: Int,
        val srcIpInt: Int,
        val dstIpInt: Int,
        val srcPort: Int,
        val dstPort: Int
    ) {
        val dstPeerId: Int get() = dstIpInt and 0xFF
        val srcPeerId: Int get() = srcIpInt and 0xFF
    }

    fun parseIpv4(packet: ByteArray, length: Int): ParsedIpv4? {
        if (length < 20 || length > packet.size) return null
        val version = (packet[0].toInt() ushr 4) and 0x0F
        if (version != 4) return null

        val ihl = (packet[0].toInt() and 0x0F) * 4
        if (ihl < 20 || ihl > length) return null

        val totalLength = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
        if (totalLength < ihl || totalLength > length) return null

        val protocol = packet[9].toInt() and 0xFF
        val srcIpInt = readInt32BE(packet, 12)
        val dstIpInt = readInt32BE(packet, 16)

        var srcPort = 0
        var dstPort = 0
        if ((protocol == PROTO_UDP || protocol == PROTO_TCP) && totalLength >= ihl + 4) {
            srcPort = ((packet[ihl].toInt() and 0xFF) shl 8) or (packet[ihl + 1].toInt() and 0xFF)
            dstPort = ((packet[ihl + 2].toInt() and 0xFF) shl 8) or (packet[ihl + 3].toInt() and 0xFF)
        }

        return ParsedIpv4(
            ihl = ihl,
            totalLength = totalLength,
            protocol = protocol,
            srcIpInt = srcIpInt,
            dstIpInt = dstIpInt,
            srcPort = srcPort,
            dstPort = dstPort
        )
    }

    fun isVirtualSubnet(ipInt: Int): Boolean = ((ipInt ushr 8) and 0xFFFFFF) == VIRTUAL_SUBNET_PREFIX_24

    fun isMinecraftMulticast(ipInt: Int): Boolean = ipInt == MINECRAFT_MULTICAST_IP_INT

    /**
     * Extracts UDP payload bytes from a validated IPv4/UDP packet.
     */
    fun extractUdpPayload(packet: ByteArray, parsed: ParsedIpv4): ByteArray? {
        if (parsed.protocol != PROTO_UDP) return null
        val udpOffset = parsed.ihl
        if (parsed.totalLength < udpOffset + 8) return null
        val udpLen = ((packet[udpOffset + 4].toInt() and 0xFF) shl 8) or (packet[udpOffset + 5].toInt() and 0xFF)
        val payloadLen = udpLen - 8
        if (payloadLen < 0 || udpOffset + 8 + payloadLen > parsed.totalLength) return null
        return packet.copyOfRange(udpOffset + 8, udpOffset + 8 + payloadLen)
    }

    /**
     * Clamps TCP SYN Maximum Segment Size (MSS) option to [maxMss] (default 1240 for MTU 1280)
     * and recomputes TCP checksum over the IPv4 pseudo-header so large Minecraft chunk frames
     * never fragment over 4G/5G cellular links.
     */
    fun clampTcpSynMss(packet: ByteArray, parsed: ParsedIpv4, maxMss: Int = 1240): Boolean {
        if (parsed.protocol != PROTO_TCP) return false
        val tcpOffset = parsed.ihl
        if (parsed.totalLength < tcpOffset + 20) return false

        val flags = packet[tcpOffset + 13].toInt() and 0xFF
        val isSyn = (flags and 0x02) != 0
        if (!isSyn) return false

        val dataOffset = ((packet[tcpOffset + 12].toInt() ushr 4) and 0x0F) * 4
        if (dataOffset <= 20 || tcpOffset + dataOffset > parsed.totalLength) return false

        var optPos = tcpOffset + 20
        val optEnd = tcpOffset + dataOffset
        var modified = false

        while (optPos < optEnd) {
            val kind = packet[optPos].toInt() and 0xFF
            if (kind == 0) break // End of Option List
            if (kind == 1) {
                optPos += 1 // NOP
                continue
            }
            if (optPos + 1 >= optEnd) break
            val optLen = packet[optPos + 1].toInt() and 0xFF
            if (optLen < 2 || optPos + optLen > optEnd) break

            if (kind == 2 && optLen == 4) {
                val currentMss = ((packet[optPos + 2].toInt() and 0xFF) shl 8) or (packet[optPos + 3].toInt() and 0xFF)
                if (currentMss > maxMss) {
                    packet[optPos + 2] = ((maxMss ushr 8) and 0xFF).toByte()
                    packet[optPos + 3] = (maxMss and 0xFF).toByte()
                    modified = true
                }
                break
            }
            optPos += optLen
        }

        if (modified) {
            val newChecksum = computeTransportChecksum(packet, parsed.ihl, parsed.totalLength, PROTO_TCP)
            packet[tcpOffset + 16] = ((newChecksum ushr 8) and 0xFF).toByte()
            packet[tcpOffset + 17] = (newChecksum and 0xFF).toByte()
        }
        return modified
    }

    /**
     * Synthesizes a complete Layer-3 IPv4 + UDP packet with valid IPv4 header checksum
     * and UDP pseudo-header checksum. Used to inject Minecraft LAN discovery beacons into TUN
     * with the Host's virtual IP (10.66.0.1) as source address.
     */
    fun buildUdpIpv4Packet(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray,
        ttl: Int = 64,
        identification: Int = 0x4857
    ): ByteArray {
        require(srcIp.size == 4 && dstIp.size == 4) { "IPv4 address must be 4 bytes" }
        val ipHeaderLen = 20
        val udpLen = 8 + payload.size
        val totalLen = ipHeaderLen + udpLen
        val packet = ByteArray(totalLen)

        // IPv4 Header (20 bytes)
        packet[0] = 0x45.toByte() // Version 4, IHL 5 (20 bytes)
        packet[1] = 0x00.toByte() // DSCP / ECN
        packet[2] = ((totalLen ushr 8) and 0xFF).toByte()
        packet[3] = (totalLen and 0xFF).toByte()
        packet[4] = ((identification ushr 8) and 0xFF).toByte()
        packet[5] = (identification and 0xFF).toByte()
        packet[6] = 0x40.toByte() // Don't Fragment
        packet[7] = 0x00.toByte()
        packet[8] = (ttl and 0xFF).toByte()
        packet[9] = PROTO_UDP.toByte()
        packet[10] = 0x00.toByte() // Header checksum placeholder
        packet[11] = 0x00.toByte()
        System.arraycopy(srcIp, 0, packet, 12, 4)
        System.arraycopy(dstIp, 0, packet, 16, 4)

        val ipChecksum = computeIpHeaderChecksum(packet, 0, ipHeaderLen)
        packet[10] = ((ipChecksum ushr 8) and 0xFF).toByte()
        packet[11] = (ipChecksum and 0xFF).toByte()

        // UDP Header (8 bytes)
        val u = ipHeaderLen
        packet[u] = ((srcPort ushr 8) and 0xFF).toByte()
        packet[u + 1] = (srcPort and 0xFF).toByte()
        packet[u + 2] = ((dstPort ushr 8) and 0xFF).toByte()
        packet[u + 3] = (dstPort and 0xFF).toByte()
        packet[u + 4] = ((udpLen ushr 8) and 0xFF).toByte()
        packet[u + 5] = (udpLen and 0xFF).toByte()
        packet[u + 6] = 0x00.toByte() // UDP checksum placeholder
        packet[u + 7] = 0x00.toByte()
        System.arraycopy(payload, 0, packet, u + 8, payload.size)

        val udpChecksum = computeTransportChecksum(packet, ipHeaderLen, totalLen, PROTO_UDP)
        packet[u + 6] = ((udpChecksum ushr 8) and 0xFF).toByte()
        packet[u + 7] = (udpChecksum and 0xFF).toByte()

        return packet
    }

    /**
     * Standard RFC 1071 16-bit one's complement IPv4 header checksum.
     */
    fun computeIpHeaderChecksum(packet: ByteArray, offset: Int, ihl: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + ihl
        while (i < end) {
            if (i == offset + 10) {
                i += 2
                continue
            }
            val word = ((packet[i].toInt() and 0xFF) shl 8) or (packet[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        return foldChecksum(sum)
    }

    /**
     * Computes TCP or UDP checksum over IPv4 pseudo-header + transport header + payload.
     */
    fun computeTransportChecksum(packet: ByteArray, ihl: Int, totalLength: Int, protocol: Int): Int {
        val transportLen = totalLength - ihl
        var sum = 0L

        // IPv4 Pseudo-header: srcIp (4) + dstIp (4) + zero (1) + proto (1) + transportLen (2)
        sum += ((packet[12].toInt() and 0xFF) shl 8) or (packet[13].toInt() and 0xFF)
        sum += ((packet[14].toInt() and 0xFF) shl 8) or (packet[15].toInt() and 0xFF)
        sum += ((packet[16].toInt() and 0xFF) shl 8) or (packet[17].toInt() and 0xFF)
        sum += ((packet[18].toInt() and 0xFF) shl 8) or (packet[19].toInt() and 0xFF)
        sum += (protocol and 0xFF)
        sum += (transportLen and 0xFFFF)

        val checksumFieldOffset = if (protocol == PROTO_TCP) ihl + 16 else ihl + 6
        var i = ihl
        while (i + 1 < totalLength) {
            if (i == checksumFieldOffset) {
                i += 2
                continue
            }
            val word = ((packet[i].toInt() and 0xFF) shl 8) or (packet[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < totalLength) {
            sum += (packet[i].toInt() and 0xFF) shl 8
        }

        val result = foldChecksum(sum)
        return if (protocol == PROTO_UDP && result == 0) 0xFFFF else result
    }

    private fun foldChecksum(initialSum: Long): Int {
        var sum = initialSum
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFFL) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFFL).toInt()
    }

    fun parseIpToBytes(ip: String): ByteArray {
        val parts = ip.trim().split(".")
        require(parts.size == 4) { "Invalid IPv4 string: $ip" }
        return ByteArray(4) { idx -> (parts[idx].toInt() and 0xFF).toByte() }
    }

    fun ipIntToString(ipInt: Int): String {
        return "${(ipInt ushr 24) and 0xFF}.${(ipInt ushr 16) and 0xFF}.${(ipInt ushr 8) and 0xFF}.${ipInt and 0xFF}"
    }

    private fun readInt32BE(buf: ByteArray, offset: Int): Int {
        return ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)
    }

    fun encodeInt64BE(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

    fun decodeInt64BE(bytes: ByteArray, offset: Int = 0): Long {
        if (bytes.size < offset + 8) return 0L
        return ByteBuffer.wrap(bytes, offset, 8).long
    }
}
