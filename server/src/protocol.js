import crypto from 'node:crypto';

export const WIRE_MAGIC_0 = 0x48; // 'H'
export const WIRE_MAGIC_1 = 0x57; // 'W'
export const WIRE_HEADER_SIZE = 12;

export const PacketType = Object.freeze({
  REGISTER: 0x01,
  REGISTER_ACK: 0x02,
  PUNCH: 0x03,
  PUNCH_ACK: 0x04,
  PING: 0x05,
  PONG: 0x06,
  DATA_DIRECT: 0x07,
  DATA_RELAY: 0x08,
  LAN_BEACON: 0x09,
  DISCOVER: 0x0a,
  DISCOVER_ACK: 0x0b,
});

export const BROADCAST_PEER_ID = 0xff;
export const SERVER_PEER_ID = 0x00;

/**
 * Deterministic 32-bit FNV-1a hash of the uppercase 6-char room code.
 * Matches Kotlin WireProtocol.computeRoomHash() bit-for-bit.
 */
export function computeRoomHash(roomCode) {
  const bytes = Buffer.from(String(roomCode).toUpperCase(), 'utf8');
  let hash = 0x811c9dc5;
  for (let i = 0; i < bytes.length; i++) {
    hash ^= bytes[i];
    hash = Math.imul(hash, 0x01000193) >>> 0;
  }
  return hash >>> 0;
}

/**
 * Parse a 12-byte HwightLAN UDP wire header.
 * Returns null if packet is malformed or does not match magic bytes.
 */
export function parseWirePacket(buf) {
  if (!Buffer.isBuffer(buf) || buf.length < WIRE_HEADER_SIZE) return null;
  if (buf[0] !== WIRE_MAGIC_0 || buf[1] !== WIRE_MAGIC_1) return null;

  const type = buf[2];
  const flags = buf[3];
  const roomHash = buf.readUInt32BE(4);
  const srcPeerId = buf[8];
  const dstPeerId = buf[9];
  const payloadLen = buf.readUInt16BE(10);

  if (buf.length < WIRE_HEADER_SIZE + payloadLen) return null;
  const payload = buf.subarray(WIRE_HEADER_SIZE, WIRE_HEADER_SIZE + payloadLen);

  return { type, flags, roomHash, srcPeerId, dstPeerId, payloadLen, payload };
}

/**
 * Build a 12-byte header + payload UDP datagram.
 */
export function encodeWirePacket({ type, flags = 0, roomHash, srcPeerId, dstPeerId, payload = Buffer.alloc(0) }) {
  const frame = Buffer.allocUnsafe(WIRE_HEADER_SIZE + payload.length);
  frame[0] = WIRE_MAGIC_0;
  frame[1] = WIRE_MAGIC_1;
  frame[2] = type & 0xff;
  frame[3] = flags & 0xff;
  frame.writeUInt32BE(roomHash >>> 0, 4);
  frame[8] = srcPeerId & 0xff;
  frame[9] = dstPeerId & 0xff;
  frame.writeUInt16BE(payload.length, 10);
  if (payload.length > 0) {
    payload.copy(frame, WIRE_HEADER_SIZE);
  }
  return frame;
}

/**
 * Constant-time SHA-256 password hash helper for optional room passwords.
 */
export function hashPassword(password) {
  if (!password) return '';
  return crypto.createHash('sha256').update(String(password)).digest('hex');
}

export function verifyPassword(provided, storedHash) {
  if (!storedHash) return true;
  const providedHash = hashPassword(provided || '');
  const a = Buffer.from(providedHash, 'hex');
  const b = Buffer.from(storedHash, 'hex');
  if (a.length !== b.length) return false;
  return crypto.timingSafeEqual(a, b);
}
