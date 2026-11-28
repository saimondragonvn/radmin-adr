export const WIRE_MAGIC_0 = 0x48; // 'H'
export const WIRE_MAGIC_1 = 0x57; // 'W'
export const WIRE_HEADER_SIZE = 12;
export const BROADCAST_PEER_ID = 0xff;

const ROOM_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const textEncoder = new TextEncoder();

/**
 * Deterministic 32-bit FNV-1a hash of the uppercase 6-char room code.
 * Matches Kotlin WireProtocol.computeRoomHash() and Node.js server bit-for-bit.
 */
export function computeRoomHash(roomCode) {
  const bytes = textEncoder.encode(String(roomCode).trim().toUpperCase());
  let hash = 0x811c9dc5;
  for (let i = 0; i < bytes.length; i++) {
    hash ^= bytes[i];
    hash = Math.imul(hash, 0x01000193) >>> 0;
  }
  return hash >>> 0;
}

/**
 * Zero-copy parser for the 12-byte HwightLAN binary WireProtocol header.
 */
export function parseWireHeader(arrayBuffer) {
  if (!(arrayBuffer instanceof ArrayBuffer) || arrayBuffer.byteLength < WIRE_HEADER_SIZE) {
    return null;
  }
  const view = new DataView(arrayBuffer);
  if (view.getUint8(0) !== WIRE_MAGIC_0 || view.getUint8(1) !== WIRE_MAGIC_1) {
    return null;
  }
  const type = view.getUint8(2);
  const flags = view.getUint8(3);
  const roomHash = view.getUint32(4, false) >>> 0;
  const srcPeerId = view.getUint8(8);
  const dstPeerId = view.getUint8(9);
  const payloadLen = view.getUint16(10, false);

  if (arrayBuffer.byteLength < WIRE_HEADER_SIZE + payloadLen) {
    return null;
  }
  return { type, flags, roomHash, srcPeerId, dstPeerId, payloadLen };
}

export function generateRoomCode() {
  const bytes = new Uint8Array(6);
  crypto.getRandomValues(bytes);
  let code = '';
  for (let i = 0; i < 6; i++) {
    code += ROOM_ALPHABET[bytes[i] % ROOM_ALPHABET.length];
  }
  return code;
}

export function generateSessionKeyBase64() {
  const raw = new Uint8Array(32);
  crypto.getRandomValues(raw);
  let bin = '';
  for (let i = 0; i < raw.length; i++) {
    bin += String.fromCharCode(raw[i]);
  }
  return btoa(bin);
}

export async function hashPassword(password) {
  if (!password) return '';
  const data = textEncoder.encode(String(password));
  const digest = await crypto.subtle.digest('SHA-256', data);
  const bytes = new Uint8Array(digest);
  let hex = '';
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, '0');
  }
  return hex;
}

export async function verifyPassword(provided, storedHash) {
  if (!storedHash) return true;
  const candidate = await hashPassword(provided || '');
  if (candidate.length !== storedHash.length) return false;
  let diff = 0;
  for (let i = 0; i < candidate.length; i++) {
    diff |= candidate.charCodeAt(i) ^ storedHash.charCodeAt(i);
  }
  return diff === 0;
}
