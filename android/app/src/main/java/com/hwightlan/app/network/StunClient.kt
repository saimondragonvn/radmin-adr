package com.hwightlan.app.network

import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom

/**
 * Lightweight, zero-dependency RFC 5389 STUN Binding client.
 *
 * Runs directly on TunnelEngine's protected UDP DatagramSocket so the NAT public ip:port
 * discovered from Google/Cloudflare STUN matches the EXACT pinhole peer PUNCH packets target!
 * Enables P2P Direct UDP Hole Punching across Wi-Fi / neighbor Wi-Fi / 4G / 5G even when
 * the Coordination Server is hosted on an HTTPS/WSS-only cloud platform (Render, Cloudflare, etc.).
 */
object StunClient {
    private const val STUN_BINDING_REQUEST = 0x0001
    private const val STUN_BINDING_RESPONSE = 0x0101
    private const val STUN_MAGIC_COOKIE = 0x2112A442
    private const val ATTR_MAPPED_ADDRESS = 0x0001
    private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020

    val PUBLIC_STUN_SERVERS = listOf(
        "stun.l.google.com" to 19302,
        "stun1.l.google.com" to 19302,
        "stun.cloudflare.com" to 3478
    )

    private val rng = SecureRandom()

    data class StunEndpoint(
        val publicIp: String,
        val publicPort: Int
    )

    /**
     * Builds a standard 20-byte RFC 5389 STUN Binding Request.
     */
    fun buildBindingRequest(): ByteArray {
        val req = ByteArray(20)
        // Message Type = 0x0001 (Binding Request)
        req[0] = ((STUN_BINDING_REQUEST ushr 8) and 0xFF).toByte()
        req[1] = (STUN_BINDING_REQUEST and 0xFF).toByte()
        // Message Length = 0
        req[2] = 0
        req[3] = 0
        // Magic Cookie = 0x2112A442
        req[4] = 0x21
        req[5] = 0x12
        req[6] = 0xA4.toByte()
        req[7] = 0x42
        // 12-byte random Transaction ID
        val txId = ByteArray(12)
        rng.nextBytes(txId)
        System.arraycopy(txId, 0, req, 8, 12)
        return req
    }

    /**
     * Quick check if a received UDP packet is an RFC 5389 STUN Binding Success Response.
     */
    fun isStunResponse(buf: ByteArray, length: Int): Boolean {
        if (length < 20 || length > buf.size) return false
        val msgType = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
        if (msgType != STUN_BINDING_RESPONSE) return false
        val cookie = ((buf[4].toInt() and 0xFF) shl 24) or
            ((buf[5].toInt() and 0xFF) shl 16) or
            ((buf[6].toInt() and 0xFF) shl 8) or
            (buf[7].toInt() and 0xFF)
        return cookie == STUN_MAGIC_COOKIE
    }

    /**
     * Parses XOR-MAPPED-ADDRESS (0x0020) or MAPPED-ADDRESS (0x0001) IPv4 endpoint from STUN response.
     */
    fun parseBindingResponse(buf: ByteArray, length: Int): StunEndpoint? {
        if (!isStunResponse(buf, length)) return null
        val msgLen = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
        val endOffset = (20 + msgLen).coerceAtMost(length)

        var pos = 20
        var fallbackMapped: StunEndpoint? = null

        while (pos + 4 <= endOffset) {
            val attrType = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val attrLen = ((buf[pos + 2].toInt() and 0xFF) shl 8) or (buf[pos + 3].toInt() and 0xFF)
            val valueStart = pos + 4
            if (valueStart + attrLen > endOffset) break

            if (attrType == ATTR_XOR_MAPPED_ADDRESS && attrLen >= 8) {
                val family = buf[valueStart + 1].toInt() and 0xFF
                if (family == 0x01) { // IPv4
                    val xPort = ((buf[valueStart + 2].toInt() and 0xFF) shl 8) or (buf[valueStart + 3].toInt() and 0xFF)
                    val port = xPort xor (STUN_MAGIC_COOKIE ushr 16)
                    val b0 = (buf[valueStart + 4].toInt() and 0xFF) xor 0x21
                    val b1 = (buf[valueStart + 5].toInt() and 0xFF) xor 0x12
                    val b2 = (buf[valueStart + 6].toInt() and 0xFF) xor 0xA4
                    val b3 = (buf[valueStart + 7].toInt() and 0xFF) xor 0x42
                    if (port in 1..65535) {
                        return StunEndpoint("$b0.$b1.$b2.$b3", port)
                    }
                }
            } else if (attrType == ATTR_MAPPED_ADDRESS && attrLen >= 8) {
                val family = buf[valueStart + 1].toInt() and 0xFF
                if (family == 0x01) { // IPv4
                    val port = ((buf[valueStart + 2].toInt() and 0xFF) shl 8) or (buf[valueStart + 3].toInt() and 0xFF)
                    val b0 = buf[valueStart + 4].toInt() and 0xFF
                    val b1 = buf[valueStart + 5].toInt() and 0xFF
                    val b2 = buf[valueStart + 6].toInt() and 0xFF
                    val b3 = buf[valueStart + 7].toInt() and 0xFF
                    if (port in 1..65535) {
                        fallbackMapped = StunEndpoint("$b0.$b1.$b2.$b3", port)
                    }
                }
            }

            // STUN attributes are padded to 4-byte boundaries
            val paddedLen = (attrLen + 3) and 0xFFFC
            pos = valueStart + paddedLen
        }
        return fallbackMapped
    }

    fun resolveStunAddresses(): List<InetSocketAddress> {
        val list = ArrayList<InetSocketAddress>(PUBLIC_STUN_SERVERS.size)
        for ((host, port) in PUBLIC_STUN_SERVERS) {
            try {
                list.add(InetSocketAddress(InetAddress.getByName(host), port))
            } catch (_: Exception) {
            }
        }
        return list
    }
}
