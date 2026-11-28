package com.hwightlan.app.network

/**
 * Compact 12-byte UDP wire protocol shared bit-for-bit with server/src/protocol.js.
 *
 * Offset | Size | Field
 * 0..1   | 2    | Magic: 'H' (0x48), 'W' (0x57)
 * 2      | 1    | PacketType
 * 3      | 1    | Flags (Bit 0 = AES-256-GCM Encrypted)
 * 4..7   | 4    | RoomHash (uint32 FNV-1a of uppercase room code)
 * 8      | 1    | SrcPeerId (1..254, matches 10.66.0.X)
 * 9      | 1    | DstPeerId (1..254, 0xFF = broadcast, 0x00 = Server)
 * 10..11 | 2    | PayloadLength (uint16 big-endian)
 * 12..   | N    | Payload
 */
object WireProtocol {
    const val MAGIC_0: Byte = 0x48 // 'H'
    const val MAGIC_1: Byte = 0x57 // 'W'
    const val HEADER_SIZE = 12

    const val TYPE_REGISTER: Byte = 0x01
    const val TYPE_REGISTER_ACK: Byte = 0x02
    const val TYPE_PUNCH: Byte = 0x03
    const val TYPE_PUNCH_ACK: Byte = 0x04
    const val TYPE_PING: Byte = 0x05
    const val TYPE_PONG: Byte = 0x06
    const val TYPE_DATA_DIRECT: Byte = 0x07
    const val TYPE_DATA_RELAY: Byte = 0x08
    const val TYPE_LAN_BEACON: Byte = 0x09
    const val TYPE_DISCOVER: Byte = 0x0A
    const val TYPE_DISCOVER_ACK: Byte = 0x0B
    const val TYPE_KEEPALIVE: Byte = 0x0C

    const val FLAG_NONE: Byte = 0x00
    const val FLAG_ENCRYPTED: Byte = 0x01

    const val SERVER_PEER_ID = 0x00
    const val BROADCAST_PEER_ID = 0xFF

    data class Frame(
        val type: Byte,
        val flags: Byte,
        val roomHash: Int,
        val srcPeerId: Int,
        val dstPeerId: Int,
        val payload: ByteArray
    ) {
        val isEncrypted: Boolean get() = (flags.toInt() and FLAG_ENCRYPTED.toInt()) != 0
    }

    /**
     * Deterministic 32-bit FNV-1a hash matching Node.js computeRoomHash().
     */
    fun computeRoomHash(roomCode: String): Int {
        val bytes = roomCode.trim().uppercase().toByteArray(Charsets.UTF_8)
        var hash = 0x811C9DC5.toInt()
        for (b in bytes) {
            hash = hash xor (b.toInt() and 0xFF)
            hash *= 0x01000193
        }
        return hash
    }

    fun encode(
        type: Byte,
        roomHash: Int,
        srcPeerId: Int,
        dstPeerId: Int,
        payload: ByteArray = ByteArray(0),
        flags: Byte = FLAG_NONE
    ): ByteArray {
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[2] = type
        out[3] = flags
        out[4] = ((roomHash ushr 24) and 0xFF).toByte()
        out[5] = ((roomHash ushr 16) and 0xFF).toByte()
        out[6] = ((roomHash ushr 8) and 0xFF).toByte()
        out[7] = (roomHash and 0xFF).toByte()
        out[8] = (srcPeerId and 0xFF).toByte()
        out[9] = (dstPeerId and 0xFF).toByte()
        out[10] = ((payload.size ushr 8) and 0xFF).toByte()
        out[11] = (payload.size and 0xFF).toByte()
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, HEADER_SIZE, payload.size)
        }
        return out
    }

    fun decode(buf: ByteArray, length: Int): Frame? {
        if (length < HEADER_SIZE || length > buf.size) return null
        if (buf[0] != MAGIC_0 || buf[1] != MAGIC_1) return null

        val type = buf[2]
        val flags = buf[3]
        val roomHash = ((buf[4].toInt() and 0xFF) shl 24) or
            ((buf[5].toInt() and 0xFF) shl 16) or
            ((buf[6].toInt() and 0xFF) shl 8) or
            (buf[7].toInt() and 0xFF)
        val srcPeerId = buf[8].toInt() and 0xFF
        val dstPeerId = buf[9].toInt() and 0xFF
        val payloadLen = ((buf[10].toInt() and 0xFF) shl 8) or (buf[11].toInt() and 0xFF)

        if (HEADER_SIZE + payloadLen > length) return null
        val payload = buf.copyOfRange(HEADER_SIZE, HEADER_SIZE + payloadLen)
        return Frame(type, flags, roomHash, srcPeerId, dstPeerId, payload)
    }
}
