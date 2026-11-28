import crypto from 'node:crypto';
import { computeRoomHash, hashPassword, verifyPassword } from './protocol.js';

const ROOM_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789'; // Excludes ambiguous 0/O/1/I
const SUBNET_PREFIX = '10.66.0.';

/**
 * Manages Virtual LAN rooms, fixed 10.66.0.x IP allocation, session keys,
 * NAT public/local endpoint tracking, and Minecraft LAN world announcements.
 */
export class RoomManager {
  constructor({ maxPeersPerRoom = 16, peerTimeoutMs = 45000 } = {}) {
    this.maxPeersPerRoom = Math.min(Math.max(maxPeersPerRoom, 2), 254);
    this.peerTimeoutMs = peerTimeoutMs;
    /** @type {Map<string, object>} roomCode -> room */
    this.roomsByCode = new Map();
    /** @type {Map<number, object>} roomHash (uint32) -> room */
    this.roomsByHash = new Map();
  }

  _generateUniqueRoomCode() {
    for (let attempt = 0; attempt < 64; attempt++) {
      const bytes = crypto.randomBytes(6);
      let code = '';
      for (let i = 0; i < 6; i++) {
        code += ROOM_ALPHABET[bytes[i] % ROOM_ALPHABET.length];
      }
      const hash = computeRoomHash(code);
      if (!this.roomsByCode.has(code) && !this.roomsByHash.has(hash)) {
        return { code, hash };
      }
    }
    throw new Error('ROOM_CODE_EXHAUSTED');
  }

  _allocatePeerId(room) {
    // Host always attempts to claim 1 (10.66.0.1); members get 2..maxPeersPerRoom
    for (let id = 1; id <= 254; id++) {
      if (!room.peers.has(id)) {
        return id;
      }
    }
    return null;
  }

  createRoom({ roomName, password = '', playerName, ws, localIp = '', localUdpPort = 0 }) {
    const cleanRoomName = String(roomName || 'HwightLAN Room').trim().slice(0, 32) || 'HwightLAN Room';
    const cleanPlayerName = String(playerName || 'Host').trim().slice(0, 24) || 'Host';

    const { code, hash } = this._generateUniqueRoomCode();
    const sessionKey = crypto.randomBytes(32).toString('base64');

    const room = {
      code,
      hash,
      name: cleanRoomName,
      passwordHash: hashPassword(password),
      hasPassword: Boolean(password),
      sessionKey,
      createdAt: Date.now(),
      hostPeerId: 1,
      lanWorld: null, // { hostPeerId, hostIp, port, motd, updatedAt }
      /** @type {Map<number, object>} peerId -> peer */
      peers: new Map(),
    };

    const peer = this._createPeerObject({
      peerId: 1,
      playerName: cleanPlayerName,
      isHost: true,
      ws,
      localIp,
      localUdpPort,
    });

    room.peers.set(1, peer);
    this.roomsByCode.set(code, room);
    this.roomsByHash.set(hash, room);

    return { room, peer };
  }

  joinRoom({ roomCode, password = '', playerName, ws, localIp = '', localUdpPort = 0 }) {
    const normalizedCode = String(roomCode || '').trim().toUpperCase();
    const room = this.roomsByCode.get(normalizedCode);
    if (!room) {
      return { error: 'ROOM_NOT_FOUND', message: `Không tìm thấy phòng với mã ${normalizedCode}` };
    }
    if (!verifyPassword(password, room.passwordHash)) {
      return { error: 'INVALID_PASSWORD', message: 'Mật khẩu phòng không chính xác' };
    }
    if (room.peers.size >= this.maxPeersPerRoom) {
      return { error: 'ROOM_FULL', message: `Phòng đã đầy (tối đa ${this.maxPeersPerRoom} người)` };
    }

    const peerId = this._allocatePeerId(room);
    if (peerId === null) {
      return { error: 'IP_POOL_EXHAUSTED', message: 'Hết dải địa chỉ IP 10.66.0.x trong phòng' };
    }

    const cleanPlayerName = String(playerName || `Player-${peerId}`).trim().slice(0, 24) || `Player-${peerId}`;
    const peer = this._createPeerObject({
      peerId,
      playerName: cleanPlayerName,
      isHost: false,
      ws,
      localIp,
      localUdpPort,
    });

    room.peers.set(peerId, peer);
    return { room, peer };
  }

  _createPeerObject({ peerId, playerName, isHost, ws, localIp, localUdpPort }) {
    return {
      peerId,
      virtualIp: `${SUBNET_PREFIX}${peerId}`,
      playerName,
      isHost,
      ws,
      publicIp: '',
      publicPort: 0,
      publicIpv6: '',
      publicIpv6Port: 0,
      localIp: String(localIp || ''),
      localUdpPort: Number(localUdpPort) || 0,
      lastSeenMs: Date.now(),
      udpRegistered: false,
    };
  }

  leaveRoom(roomCode, peerId) {
    const room = this.roomsByCode.get(roomCode);
    if (!room) return null;
    const removed = room.peers.get(peerId);
    if (!removed) return null;

    room.peers.delete(peerId);

    // If Host leaves and room still has members, promote the lowest peerId to Host
    let newHostPeerId = room.hostPeerId;
    if (room.peers.size === 0) {
      this.roomsByCode.delete(room.code);
      this.roomsByHash.delete(room.hash);
      return { room, removed, roomClosed: true, newHostPeerId: null };
    }

    if (peerId === room.hostPeerId) {
      const sortedIds = [...room.peers.keys()].sort((a, b) => a - b);
      newHostPeerId = sortedIds[0];
      room.hostPeerId = newHostPeerId;
      const promoted = room.peers.get(newHostPeerId);
      if (promoted) promoted.isHost = true;
      if (room.lanWorld && room.lanWorld.hostPeerId === peerId) {
        room.lanWorld = null;
      }
    }

    return { room, removed, roomClosed: false, newHostPeerId };
  }

  updatePeerUdpEndpoint(roomHash, peerId, publicIp, publicPort, localIp = '', localUdpPort = 0) {
    const room = this.roomsByHash.get(roomHash >>> 0);
    if (!room) return null;
    const peer = room.peers.get(peerId);
    if (!peer) return null;

    const changed =
      peer.publicIp !== publicIp ||
      peer.publicPort !== publicPort ||
      (localIp && peer.localIp !== localIp) ||
      (localUdpPort > 0 && peer.localUdpPort !== localUdpPort);

    peer.publicIp = publicIp;
    peer.publicPort = publicPort;
    if (localIp) peer.localIp = localIp;
    if (localUdpPort > 0) peer.localUdpPort = localUdpPort;
    peer.udpRegistered = true;
    peer.lastSeenMs = Date.now();

    return { room, peer, changed };
  }

  updateLanWorld(roomCode, peerId, { port, motd }) {
    const room = this.roomsByCode.get(roomCode);
    if (!room) return null;
    const peer = room.peers.get(peerId);
    if (!peer) return null;

    const numericPort = Number(port) || 0;
    if (numericPort <= 0 || numericPort > 65535) {
      room.lanWorld = null;
    } else {
      room.lanWorld = {
        hostPeerId: peer.peerId,
        hostIp: peer.virtualIp,
        port: numericPort,
        motd: String(motd || `${peer.playerName}'s Minecraft World`).slice(0, 96),
        updatedAt: Date.now(),
      };
    }
    return room;
  }

  touchPeer(roomCode, peerId) {
    const room = this.roomsByCode.get(roomCode);
    const peer = room?.peers.get(peerId);
    if (peer) peer.lastSeenMs = Date.now();
  }

  serializePeer(peer) {
    return {
      peerId: peer.peerId,
      virtualIp: peer.virtualIp,
      playerName: peer.playerName,
      isHost: peer.isHost,
      publicIp: peer.publicIp,
      publicPort: peer.publicPort,
      publicIpv6: peer.publicIpv6 || '',
      publicIpv6Port: peer.publicIpv6Port || 0,
      localIp: peer.localIp,
      localUdpPort: peer.localUdpPort,
      udpRegistered: peer.udpRegistered,
    };
  }

  serializeRoomState(room) {
    return {
      roomCode: room.code,
      roomName: room.name,
      hasPassword: room.hasPassword,
      hostPeerId: room.hostPeerId,
      lanWorld: room.lanWorld,
      peers: [...room.peers.values()].map((p) => this.serializePeer(p)),
    };
  }

  broadcastRoom(room, payloadObj, excludePeerId = -1) {
    for (const peer of room.peers.values()) {
      if (peer.peerId === excludePeerId) continue;
      if (peer.ws && !peer.ws.closed) {
        peer.ws.sendJson(payloadObj);
      }
    }
  }

  pruneStalePeers(now = Date.now()) {
    const evicted = [];
    for (const room of [...this.roomsByCode.values()]) {
      for (const peer of [...room.peers.values()]) {
        if (now - peer.lastSeenMs > this.peerTimeoutMs) {
          evicted.push({ roomCode: room.code, peerId: peer.peerId, ws: peer.ws });
        }
      }
    }
    return evicted;
  }

  getStats() {
    let totalPeers = 0;
    for (const r of this.roomsByCode.values()) {
      totalPeers += r.peers.size;
    }
    return {
      activeRooms: this.roomsByCode.size,
      activePeers: totalPeers,
    };
  }
}
