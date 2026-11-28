package com.hwightlan.app.network

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

class PacketAndProtocolTest {

    @Test
    fun `synthesized Minecraft LAN IPv4 UDP packet has valid IPv4 and UDP checksums`() {
        val payload = MinecraftLanParser.buildPayload("Steve - Survival", 54321)
        val packets = MinecraftLanParser.buildClientTunInjectionPackets(
            hostVirtualIp = "10.66.0.1",
            myVirtualIp = "10.66.0.2",
            beaconPayload = payload
        )
        assertEquals(2, packets.size)

        val unicast = packets[0]
        val parsed = Ipv4PacketUtil.parseIpv4(unicast, unicast.size)
        assertNotNull(parsed)
        assertEquals(Ipv4PacketUtil.PROTO_UDP, parsed!!.protocol)
        assertEquals("10.66.0.1", Ipv4PacketUtil.ipIntToString(parsed.srcIpInt))
        assertEquals("10.66.0.2", Ipv4PacketUtil.ipIntToString(parsed.dstIpInt))
        assertEquals(4445, parsed.dstPort)

        // Verify RFC 1071 IPv4 header checksum matches stored value
        val storedIpCsum = ((unicast[10].toInt() and 0xFF) shl 8) or (unicast[11].toInt() and 0xFF)
        assertEquals(storedIpCsum, Ipv4PacketUtil.computeIpHeaderChecksum(unicast, 0, 20))

        // Verify UDP pseudo-header checksum matches stored value
        val storedUdpCsum = ((unicast[26].toInt() and 0xFF) shl 8) or (unicast[27].toInt() and 0xFF)
        assertEquals(storedUdpCsum, Ipv4PacketUtil.computeTransportChecksum(unicast, 20, unicast.size, Ipv4PacketUtil.PROTO_UDP))

        // Verify extracted UDP payload parses back into identical Minecraft LAN beacon
        val extracted = Ipv4PacketUtil.extractUdpPayload(unicast, parsed)
        assertNotNull(extracted)
        val beacon = MinecraftLanParser.parse(extracted!!)
        assertNotNull(beacon)
        assertEquals(54321, beacon!!.port)
        assertEquals("Steve - Survival", beacon.motd)
    }

    @Test
    fun `TCP SYN MSS clamping rewrites 1460 down to 1240 and updates TCP checksum`() {
        // Build minimal 20-byte IPv4 + 24-byte TCP SYN packet with MSS = 1460 (0x05B4)
        val pkt = ByteArray(44)
        pkt[0] = 0x45
        pkt[2] = 0x00
        pkt[3] = 44
        pkt[8] = 64
        pkt[9] = Ipv4PacketUtil.PROTO_TCP.toByte()
        // src 10.66.0.2 -> dst 10.66.0.1
        pkt[12] = 10; pkt[13] = 66; pkt[14] = 0; pkt[15] = 2
        pkt[16] = 10; pkt[17] = 66; pkt[18] = 0; pkt[19] = 1
        // TCP header offset 20: dataOffset = 6 words (24 bytes), SYN flag = 0x02
        pkt[20] = 0xC0.toByte(); pkt[21] = 0x01
        pkt[22] = 0xD4.toByte(); pkt[23] = 0x31 // dstPort 54321
        pkt[32] = 0x60 // Data offset 6 * 4 = 24 bytes
        pkt[33] = 0x02 // SYN
        // TCP Option: Kind=2 (MSS), Len=4, Value=1460 (0x05B4)
        pkt[40] = 0x02; pkt[41] = 0x04; pkt[42] = 0x05; pkt[43] = 0xB4.toByte()

        val parsed = Ipv4PacketUtil.parseIpv4(pkt, pkt.size)!!
        val clamped = Ipv4PacketUtil.clampTcpSynMss(pkt, parsed, maxMss = 1240)
        assertTrue(clamped)

        val newMss = ((pkt[42].toInt() and 0xFF) shl 8) or (pkt[43].toInt() and 0xFF)
        assertEquals(1240, newMss)

        val storedTcpCsum = ((pkt[36].toInt() and 0xFF) shl 8) or (pkt[37].toInt() and 0xFF)
        assertEquals(storedTcpCsum, Ipv4PacketUtil.computeTransportChecksum(pkt, 20, pkt.size, Ipv4PacketUtil.PROTO_TCP))
    }

    @Test
    fun `WireProtocol and RoomCrypto AES-256-GCM round-trip and reject tampering`() {
        val rawKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val keyB64 = Base64.getEncoder().encodeToString(rawKey)
        val cryptoA = RoomCrypto(keyB64, peerId = 1)
        val cryptoB = RoomCrypto(keyB64, peerId = 2)

        val secretPacket = "MINECRAFT_CHUNK_DATA_PAYLOAD".toByteArray()
        val encrypted = cryptoA.encrypt(secretPacket)

        val roomHash = WireProtocol.computeRoomHash("HW7K2P")
        val frameBytes = WireProtocol.encode(
            type = WireProtocol.TYPE_DATA_DIRECT,
            roomHash = roomHash,
            srcPeerId = 1,
            dstPeerId = 2,
            payload = encrypted,
            flags = WireProtocol.FLAG_ENCRYPTED
        )

        val decoded = WireProtocol.decode(frameBytes, frameBytes.size)
        assertNotNull(decoded)
        assertEquals(roomHash, decoded!!.roomHash)
        assertEquals(1, decoded.srcPeerId)
        assertEquals(2, decoded.dstPeerId)
        assertTrue(decoded.isEncrypted)

        val decrypted = cryptoB.decrypt(decoded.payload)
        assertNotNull(decrypted)
        assertArrayEquals(secretPacket, decrypted)

        // Tamper 1 bit -> GCM auth tag MUST fail closed
        val tampered = decoded.payload.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x01).toByte()
        assertNull(cryptoB.decrypt(tampered))

        // Verify Zero-Allocation encryptInto / decryptInto hot-path at header offset 12
        val wireScratch = ByteArray(256)
        val plainScratch = ByteArray(256)
        val encLen = cryptoA.encryptInto(secretPacket, 0, secretPacket.size, wireScratch, WireProtocol.HEADER_SIZE)
        val decLen = cryptoB.decryptInto(wireScratch, WireProtocol.HEADER_SIZE, encLen, plainScratch, 0)
        assertEquals(secretPacket.size, decLen)
        assertArrayEquals(secretPacket, plainScratch.copyOf(decLen))
    }

    @Test
    fun `ServerAutoDiscovery builds health URLs and distinguishes private LAN vs public VPS`() {
        assertEquals("http://192.168.1.130:8080/health", ServerAutoDiscovery.buildHealthUrl("ws://192.168.1.130:8080/ws"))
        assertEquals("https://lan.example.com/health", ServerAutoDiscovery.buildHealthUrl("wss://lan.example.com/ws"))
        assertEquals(8080, ServerAutoDiscovery.extractPortFromWsUrl("ws://192.168.1.130:8080/ws"))
        assertEquals(443, ServerAutoDiscovery.extractPortFromWsUrl("wss://lan.example.com/ws"))
        assertTrue(ServerAutoDiscovery.isPrivateIpv4Host("192.168.1.130"))
        assertTrue(!ServerAutoDiscovery.isPrivateIpv4Host("103.20.99.55"))

        val discFrame = WireProtocol.encode(
            type = WireProtocol.TYPE_DISCOVER,
            roomHash = 0,
            srcPeerId = 0,
            dstPeerId = WireProtocol.SERVER_PEER_ID
        )
        val parsed = WireProtocol.decode(discFrame, discFrame.size)
        assertNotNull(parsed)
        assertEquals(WireProtocol.TYPE_DISCOVER, parsed!!.type)
    }

    @Test
    fun `StunClient builds RFC 5389 request and parses XOR-MAPPED-ADDRESS IPv4 response`() {
        val req = StunClient.buildBindingRequest()
        assertEquals(20, req.size)
        assertEquals(0x00, req[0].toInt() and 0xFF)
        assertEquals(0x01, req[1].toInt() and 0xFF)
        assertEquals(0x21, req[4].toInt() and 0xFF)
        assertEquals(0x12, req[5].toInt() and 0xFF)

        // Craft valid STUN Binding Success Response with XOR-MAPPED-ADDRESS for 113.160.10.25:51234
        // Port 51234 (0xC822) XOR 0x2112 = 0xE930
        // IP 113.160.10.25 XOR 0x21.0x12.0xA4.0x42 = (0x71^0x21=0x50, 0xA0^0x12=0xB2, 0x0A^0xA4=0xAE, 0x19^0x42=0x5B)
        val resp = byteArrayOf(
            0x01, 0x01, 0x00, 0x0C, // Binding Success Response, length 12
            0x21, 0x12, 0xA4.toByte(), 0x42, // Magic Cookie
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, // Transaction ID
            0x00, 0x20, 0x00, 0x08, // Attr XOR-MAPPED-ADDRESS, len 8
            0x00, 0x01, 0xE9.toByte(), 0x30, // Family IPv4, XOR Port
            0x50, 0xB2.toByte(), 0xAE.toByte(), 0x5B // XOR IP
        )
        assertTrue(StunClient.isStunResponse(resp, resp.size))
        val parsed = StunClient.parseBindingResponse(resp, resp.size)
        assertNotNull(parsed)
        assertEquals("113.160.10.25", parsed!!.publicIp)
        assertEquals(51234, parsed.publicPort)
        assertTrue(!parsed.isIpv6)

        // Also verify RFC 5389 IPv6 XOR-MAPPED-ADDRESS (family = 0x02) for 2405:4802::1 port 41820
        val txId = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)
        val cookieAndTx = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42) + txId
        val rawV6 = java.net.InetAddress.getByName("2405:4802::1").address
        val xorV6 = ByteArray(16) { i -> ((rawV6[i].toInt() and 0xFF) xor (cookieAndTx[i].toInt() and 0xFF)).toByte() }
        val xorPort = 41820 xor 0x2112
        val respV6 = byteArrayOf(
            0x01, 0x01, 0x00, 0x18,
            0x21, 0x12, 0xA4.toByte(), 0x42
        ) + txId + byteArrayOf(
            0x00, 0x20, 0x00, 0x14,
            0x00, 0x02, ((xorPort ushr 8) and 0xFF).toByte(), (xorPort and 0xFF).toByte()
        ) + xorV6
        val parsedV6 = StunClient.parseBindingResponse(respV6, respV6.size)
        assertNotNull(parsedV6)
        assertTrue(parsedV6!!.isIpv6)
        assertEquals(41820, parsedV6.publicPort)
        assertEquals(
            java.net.InetAddress.getByName("2405:4802::1"),
            java.net.InetAddress.getByName(parsedV6.publicIp)
        )
    }
}
