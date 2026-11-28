package com.hwightlan.app.network

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom

/**
 * Dual-Stack RFC 5389 STUN Binding client (supports BOTH IPv4 and Global IPv6).
 *
 * Runs directly on TunnelEngine's protected dual-stack DatagramSocket so discovered
 * NAT pinholes match the exact socket receiving peer PUNCH frames.
 */
object StunClient {
    private const val STUN_BINDING_REQUEST = 0x0001
    private const val STUN_BINDING_RESPONSE = 0x0101
    private const val STUN_MAGIC_COOKIE = 0x2112A442
    private const val ATTR_MAPPED_ADDRESS = 0x0001
    private const val ATTR_XOR_MAPPED_ADDRESS = 0x0020

    val IPV4_STUN_PRIMARY = "stun.l.google.com" to 19302
    val IPV4_STUN_SECONDARY = "stun.cloudflare.com" to 3478
    val IPV6_STUN_PRIMARY = "stun.l.google.com" to 19302

    private val rng = SecureRandom()

    data class StunEndpoint(
        val publicIp: String,
        val publicPort: Int,
        val isIpv6: Boolean
    )

    fun buildBindingRequest(): ByteArray {
        val req = ByteArray(20)
        req[0] = ((STUN_BINDING_REQUEST ushr 8) and 0xFF).toByte()
        req[1] = (STUN_BINDING_REQUEST and 0xFF).toByte()
        req[2] = 0
        req[3] = 0
        req[4] = 0x21
        req[5] = 0x12
        req[6] = 0xA4.toByte()
        req[7] = 0x42
        val txId = ByteArray(12)
        rng.nextBytes(txId)
        System.arraycopy(txId, 0, req, 8, 12)
        return req
    }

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
     * Parses RFC 5389 XOR-MAPPED-ADDRESS (IPv4 & IPv6) or MAPPED-ADDRESS.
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

            if (attrType == ATTR_XOR_MAPPED_ADDRESS) {
                val family = if (attrLen >= 2) buf[valueStart + 1].toInt() and 0xFF else 0
                if (family == 0x01 && attrLen >= 8) {
                    val xPort = ((buf[valueStart + 2].toInt() and 0xFF) shl 8) or (buf[valueStart + 3].toInt() and 0xFF)
                    val port = xPort xor (STUN_MAGIC_COOKIE ushr 16)
                    val b0 = (buf[valueStart + 4].toInt() and 0xFF) xor 0x21
                    val b1 = (buf[valueStart + 5].toInt() and 0xFF) xor 0x12
                    val b2 = (buf[valueStart + 6].toInt() and 0xFF) xor 0xA4
                    val b3 = (buf[valueStart + 7].toInt() and 0xFF) xor 0x42
                    if (port in 1..65535) {
                        return StunEndpoint("$b0.$b1.$b2.$b3", port, isIpv6 = false)
                    }
                } else if (family == 0x02 && attrLen >= 20) {
                    val xPort = ((buf[valueStart + 2].toInt() and 0xFF) shl 8) or (buf[valueStart + 3].toInt() and 0xFF)
                    val port = xPort xor (STUN_MAGIC_COOKIE ushr 16)
                    // RFC 5389 §15.2: XOR 16-byte IPv6 with [4-byte Magic Cookie || 12-byte TxID] = buf[4..19]
                    val ipBytes = ByteArray(16) { idx ->
                        ((buf[valueStart + 4 + idx].toInt() and 0xFF) xor (buf[4 + idx].toInt() and 0xFF)).toByte()
                    }
                    if (port in 1..65535) {
                        val ipStr = InetAddress.getByAddress(ipBytes).hostAddress?.substringBefore('%') ?: ""
                        if (ipStr.isNotBlank()) {
                            return StunEndpoint(ipStr, port, isIpv6 = true)
                        }
                    }
                }
            } else if (attrType == ATTR_MAPPED_ADDRESS && attrLen >= 8) {
                val family = buf[valueStart + 1].toInt() and 0xFF
                if (family == 0x01) {
                    val port = ((buf[valueStart + 2].toInt() and 0xFF) shl 8) or (buf[valueStart + 3].toInt() and 0xFF)
                    val b0 = buf[valueStart + 4].toInt() and 0xFF
                    val b1 = buf[valueStart + 5].toInt() and 0xFF
                    val b2 = buf[valueStart + 6].toInt() and 0xFF
                    val b3 = buf[valueStart + 7].toInt() and 0xFF
                    if (port in 1..65535) {
                        fallbackMapped = StunEndpoint("$b0.$b1.$b2.$b3", port, isIpv6 = false)
                    }
                }
            }

            val paddedLen = (attrLen + 3) and 0xFFFC
            pos = valueStart + paddedLen
        }
        return fallbackMapped
    }

    data class DualStackStunTargets(
        val ipv4Primary: InetSocketAddress?,
        val ipv4Secondary: InetSocketAddress?,
        val ipv6Primary: InetSocketAddress?
    )

    fun resolveDualStackTargets(): DualStackStunTargets {
        val v4Primary = resolveAddressByFamily(IPV4_STUN_PRIMARY.first, IPV4_STUN_PRIMARY.second, wantIpv6 = false)
        val v4Secondary = resolveAddressByFamily(IPV4_STUN_SECONDARY.first, IPV4_STUN_SECONDARY.second, wantIpv6 = false)
        val v6Primary = resolveAddressByFamily(IPV6_STUN_PRIMARY.first, IPV6_STUN_PRIMARY.second, wantIpv6 = true)
        return DualStackStunTargets(v4Primary, v4Secondary, v6Primary)
    }

    private fun resolveAddressByFamily(host: String, port: Int, wantIpv6: Boolean): InetSocketAddress? {
        return try {
            val all = InetAddress.getAllByName(host)
            val chosen = if (wantIpv6) {
                all.firstOrNull { it is Inet6Address }
            } else {
                all.firstOrNull { it is Inet4Address }
            }
            chosen?.let { InetSocketAddress(it, port) }
        } catch (_: Exception) {
            null
        }
    }
}
