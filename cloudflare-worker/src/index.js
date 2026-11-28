import { DurableObject } from 'cloudflare:workers';
import {
  BROADCAST_PEER_ID,
  computeRoomHash,
  generateRoomCode,
  generateSessionKeyBase64,
  hashPassword,
  parseWireHeader,
  verifyPassword,
} from './protocol.js';

const SUBNET_PREFIX = '10.66.0.';

/**
 * Permanent, zero-cold-start Cloudflare Durable Object Coordination & WSS Binary Relay Hub.
 *
 * Uses:
 *  - SQLite-backed storage (available on Cloudflare Free Plan via `new_sqlite_classes`)
 *  - WebSocket Hibernation API (`ctx.acceptWebSocket` + `serializeAttachment`) for 0 idle cost
 *  - O(1) in-memory socket routing index automatically reconstructed after hibernation
 *  - End-to-end encrypted AES-256-GCM binary frame relay (zero inspection) + Google STUN signaling
 */
export class HwightRoomHub extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.maxPeersPerRoom = Math.min(Math.max(Number(env.MAX_PEERS_PER_ROOM || 16), 2), 254);
    this.peerTimeoutMs = Number(env.PEER_TIMEOUT_MS || 60000);
    this.wsRelayedPackets = 0;
    this.relayedBytes = 0;
    this._roomSockets = null; // Lazy Map<roomCode, Map<peerId, WebSocket>>
    this._lastTouchWrite = new Map(); // Throttle SQLite last_seen writes during high-FPS gameplay

    ctx.blockConcurrencyWhile(async () => {
      this.ctx.storage.sql.exec(`
        CREATE TABLE IF NOT EXISTS rooms (
          code TEXT PRIMARY KEY,
          hash INTEGER NOT NULL UNIQUE,
          name TEXT NOT NULL,
          password_hash TEXT NOT NULL,
          has_password INTEGER NOT NULL,
          session_key TEXT NOT NULL,
          host_peer_id INTEGER NOT NULL,
          lan_world_json TEXT,
          created_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS peers (
          room_code TEXT NOT NULL,
          peer_id INTEGER NOT NULL,
          virtual_ip TEXT NOT NULL,
          player_name TEXT NOT NULL,
          is_host INTEGER NOT NULL,
          public_ip TEXT NOT NULL DEFAULT '',
          public_port INTEGER NOT NULL DEFAULT 0,
          public_ipv6 TEXT NOT NULL DEFAULT '',
          public_ipv6_port INTEGER NOT NULL DEFAULT 0,
          local_ip TEXT NOT NULL DEFAULT '',
          local_udp_port INTEGER NOT NULL DEFAULT 0,
          last_seen_ms INTEGER NOT NULL,
          PRIMARY KEY (room_code, peer_id)
        );
      `);
      // Safe idempotent migration for existing SQLite Durable Object instances
      try {
        this.ctx.storage.sql.exec("ALTER TABLE peers ADD COLUMN public_ipv6 TEXT NOT NULL DEFAULT ''");
      } catch {
        // Column already exists
      }
      try {
        this.ctx.storage.sql.exec('ALTER TABLE peers ADD COLUMN public_ipv6_port INTEGER NOT NULL DEFAULT 0');
      } catch {
        // Column already exists
      }
    });
  }

  /**
   * RPC method called by the Worker fetch() handler for GET /health.
   */
  async getHealth() {
    this._reconcileOrphanPeers();
    const roomCount = this.ctx.storage.sql.exec('SELECT COUNT(*) AS c FROM rooms').one().c;
    const peerCount = this.ctx.storage.sql.exec('SELECT COUNT(*) AS c FROM peers').one().c;
    return {
      service: 'HwightLAN Coordination & Relay Server (Cloudflare Edge)',
      version: '2.0.0',
      status: 'ok',
      udpAvailable: false,
      wsRelayAvailable: true,
      udpPort: 41820,
      activeRooms: Number(roomCount),
      activePeers: Number(peerCount),
      relayedPackets: 0,
      wsRelayedPackets: this.wsRelayedPackets,
      relayedBytes: this.relayedBytes,
    };
  }

  async fetch(request) {
    const upgradeHeader = request.headers.get('Upgrade');
    if (!upgradeHeader || upgradeHeader.toLowerCase() !== 'websocket') {
      return new Response('Expected WebSocket upgrade', { status: 426 });
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);

    this.ctx.acceptWebSocket(server);
    server.serializeAttachment({ roomCode: null, peerId: null });

    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws, message) {
    this._ensureSocketIndex();
    const att = ws.deserializeAttachment() || { roomCode: null, peerId: null };

    // Fast Path: Tier-3 Binary WebSocket Relay (AES-256-GCM IPv4 & Minecraft LAN Beacon)
    if (message instanceof ArrayBuffer) {
      if (!att.roomCode || att.peerId === null) return;
      const hdr = parseWireHeader(message);
      if (!hdr || hdr.srcPeerId !== att.peerId) return;

      const roomRow = this._getRoomRow(att.roomCode);
      if (!roomRow || (roomRow.hash >>> 0) !== hdr.roomHash) return;

      this._touchPeerThrottled(att.roomCode, att.peerId);
      const socketMap = this._roomSockets.get(att.roomCode);
      if (!socketMap) return;

      if (hdr.dstPeerId === BROADCAST_PEER_ID) {
        for (const [targetPeerId, targetWs] of socketMap.entries()) {
          if (targetPeerId === att.peerId) continue;
          try {
            targetWs.send(message);
            this.wsRelayedPackets++;
            this.relayedBytes += message.byteLength;
          } catch {
            // Closed peer cleaned up via webSocketClose / alarm
          }
        }
      } else {
        const targetWs = socketMap.get(hdr.dstPeerId);
        if (targetWs) {
          try {
            targetWs.send(message);
            this.wsRelayedPackets++;
            this.relayedBytes += message.byteLength;
          } catch {
            // Closed peer cleaned up via webSocketClose / alarm
          }
        }
      }
      return;
    }

    // Control Plane: JSON signaling
    let msg;
    try {
      msg = JSON.parse(typeof message === 'string' ? message : new TextDecoder().decode(message));
    } catch {
      this._sendJson(ws, { type: 'error', code: 'BAD_JSON', message: 'Invalid JSON payload' });
      return;
    }

    switch (msg.type) {
      case 'create_room': {
        this._handleLeave(ws, att);
        await this._handleCreateRoom(ws, msg);
        break;
      }
      case 'join_room': {
        this._handleLeave(ws, att);
        await this._handleJoinRoom(ws, msg);
        break;
      }
      case 'update_endpoint': {
        this._handleUpdateEndpoint(att, msg);
        break;
      }
      case 'punch_sync': {
        if (att.roomCode && att.peerId !== null) {
          this._broadcastRoomJson(
            att.roomCode,
            { type: 'punch_now', fromPeerId: att.peerId, ts: Date.now() },
            att.peerId,
          );
        }
        break;
      }
      case 'lan_announce': {
        this._handleLanAnnounce(att, msg);
        break;
      }
      case 'heartbeat': {
        if (att.roomCode && att.peerId !== null) {
          this._touchPeerThrottled(att.roomCode, att.peerId, true);
        }
        this._sendJson(ws, { type: 'heartbeat_ack', ts: msg.ts || Date.now() });
        break;
      }
      case 'leave_room': {
        this._handleLeave(ws, att);
        this._sendJson(ws, { type: 'room_left' });
        break;
      }
      default: {
        this._sendJson(ws, { type: 'error', code: 'UNKNOWN_TYPE', message: `Unsupported message: ${msg.type}` });
      }
    }
  }

  async webSocketClose(ws) {
    this._ensureSocketIndex();
    const att = ws.deserializeAttachment() || { roomCode: null, peerId: null };
    this._handleLeave(ws, att);
  }

  async webSocketError(ws) {
    this._ensureSocketIndex();
    const att = ws.deserializeAttachment() || { roomCode: null, peerId: null };
    this._handleLeave(ws, att);
  }

  async alarm() {
    this._ensureSocketIndex();
    const cutoff = Date.now() - this.peerTimeoutMs;
    const staleRows = this.ctx.storage.sql
      .exec('SELECT room_code, peer_id FROM peers WHERE last_seen_ms < ?', cutoff)
      .toArray();

    for (const row of staleRows) {
      const targetWs = this._roomSockets.get(row.room_code)?.get(row.peer_id);
      if (targetWs) {
        try {
          targetWs.close(4000, 'Heartbeat timeout');
        } catch {
          // Ignore close errors
        }
      }
      this._removePeerFromRoom(row.room_code, row.peer_id);
    }

    this._reconcileOrphanPeers();
    const remaining = this.ctx.storage.sql.exec('SELECT COUNT(*) AS c FROM rooms').one().c;
    if (Number(remaining) > 0) {
      await this.ctx.storage.setAlarm(Date.now() + 30_000);
    }
  }

  async _handleCreateRoom(ws, msg) {
    const cleanRoomName = String(msg.roomName || 'HwightLAN Room').trim().slice(0, 32) || 'HwightLAN Room';
    const cleanPlayerName = String(msg.playerName || 'Host').trim().slice(0, 24) || 'Host';
    const password = String(msg.password || '');
    const passwordHash = await hashPassword(password);
    const sessionKey = generateSessionKeyBase64();

    let roomCode = '';
    let roomHash = 0;
    for (let attempt = 0; attempt < 32; attempt++) {
      const candidate = generateRoomCode();
      const hash = computeRoomHash(candidate);
      const exists = this.ctx.storage.sql
        .exec('SELECT code FROM rooms WHERE code = ? OR hash = ?', candidate, hash)
        .toArray();
      if (exists.length === 0) {
        roomCode = candidate;
        roomHash = hash;
        break;
      }
    }
    if (!roomCode) {
      this._sendJson(ws, { type: 'error', code: 'ROOM_CODE_EXHAUSTED', message: 'Không thể tạo mã phòng mới' });
      return;
    }

    const now = Date.now();
    const virtualIp = `${SUBNET_PREFIX}1`;
    const localIp = String(msg.localIp || '');
    const localUdpPort = Number(msg.localUdpPort) || 0;

    this.ctx.storage.sql.exec(
      `INSERT INTO rooms (code, hash, name, password_hash, has_password, session_key, host_peer_id, lan_world_json, created_at)
       VALUES (?, ?, ?, ?, ?, ?, 1, NULL, ?)`,
      roomCode,
      roomHash,
      cleanRoomName,
      passwordHash,
      password ? 1 : 0,
      sessionKey,
      now,
    );

    this.ctx.storage.sql.exec(
      `INSERT INTO peers (room_code, peer_id, virtual_ip, player_name, is_host, public_ip, public_port, local_ip, local_udp_port, last_seen_ms)
       VALUES (?, 1, ?, ?, 1, '', 0, ?, ?, ?)`,
      roomCode,
      virtualIp,
      cleanPlayerName,
      localIp,
      localUdpPort,
      now,
    );

    this._attachSocket(ws, roomCode, 1);
    await this._ensureCleanupAlarm();

    this._sendJson(ws, {
      type: 'room_joined',
      isHost: true,
      peerId: 1,
      virtualIp,
      subnetMask: 24,
      sessionKey,
      udpPort: 41820,
      room: this._serializeRoomState(roomCode),
    });
  }

  async _handleJoinRoom(ws, msg) {
    const normalizedCode = String(msg.roomCode || '').trim().toUpperCase();
    const room = this._getRoomRow(normalizedCode);
    if (!room) {
      this._sendJson(ws, {
        type: 'error',
        code: 'ROOM_NOT_FOUND',
        message: `Không tìm thấy phòng với mã ${normalizedCode}`,
      });
      return;
    }

    const pwValid = await verifyPassword(msg.password || '', room.password_hash);
    if (!pwValid) {
      this._sendJson(ws, {
        type: 'error',
        code: 'INVALID_PASSWORD',
        message: 'Mật khẩu phòng không chính xác',
      });
      return;
    }

    const existingPeers = this._getPeerRows(normalizedCode);
    if (existingPeers.length >= this.maxPeersPerRoom) {
      this._sendJson(ws, {
        type: 'error',
        code: 'ROOM_FULL',
        message: `Phòng đã đầy (tối đa ${this.maxPeersPerRoom} người)`,
      });
      return;
    }

    const usedIds = new Set(existingPeers.map((p) => p.peer_id));
    let peerId = null;
    for (let id = 1; id <= 254; id++) {
      if (!usedIds.has(id)) {
        peerId = id;
        break;
      }
    }
    if (peerId === null) {
      this._sendJson(ws, {
        type: 'error',
        code: 'IP_POOL_EXHAUSTED',
        message: 'Hết dải địa chỉ IP 10.66.0.x trong phòng',
      });
      return;
    }

    const now = Date.now();
    const virtualIp = `${SUBNET_PREFIX}${peerId}`;
    const cleanPlayerName = String(msg.playerName || `Player-${peerId}`).trim().slice(0, 24) || `Player-${peerId}`;
    const localIp = String(msg.localIp || '');
    const localUdpPort = Number(msg.localUdpPort) || 0;

    this.ctx.storage.sql.exec(
      `INSERT INTO peers (room_code, peer_id, virtual_ip, player_name, is_host, public_ip, public_port, local_ip, local_udp_port, last_seen_ms)
       VALUES (?, ?, ?, ?, 0, '', 0, ?, ?, ?)`,
      normalizedCode,
      peerId,
      virtualIp,
      cleanPlayerName,
      localIp,
      localUdpPort,
      now,
    );

    this._attachSocket(ws, normalizedCode, peerId);
    await this._ensureCleanupAlarm();

    const roomState = this._serializeRoomState(normalizedCode);
    const joinedPeer = roomState.peers.find((p) => p.peerId === peerId);

    this._sendJson(ws, {
      type: 'room_joined',
      isHost: false,
      peerId,
      virtualIp,
      subnetMask: 24,
      sessionKey: room.session_key,
      udpPort: 41820,
      room: roomState,
    });

    this._broadcastRoomJson(
      normalizedCode,
      {
        type: 'peer_joined',
        peer: joinedPeer,
        room: roomState,
      },
      peerId,
    );
  }

  _handleUpdateEndpoint(att, msg) {
    if (!att.roomCode || att.peerId === null) return;
    const pubIp = String(msg.publicIp || '').trim();
    const pubPort = Number(msg.publicPort) || 0;
    const pubIpv6 = String(msg.publicIpv6 || '').trim();
    const pubIpv6Port = Number(msg.publicIpv6Port) || 0;
    const locIp = String(msg.localIp || '').trim();
    const locPort = Number(msg.localUdpPort) || 0;
    const hasIpv4 = Boolean(pubIp && pubPort > 0 && pubPort <= 65535);
    const hasIpv6 = Boolean(pubIpv6 && pubIpv6Port > 0 && pubIpv6Port <= 65535);
    if (!hasIpv4 && !hasIpv6) return;

    const current = this.ctx.storage.sql
      .exec(
        'SELECT public_ip, public_port, public_ipv6, public_ipv6_port, local_ip, local_udp_port FROM peers WHERE room_code = ? AND peer_id = ?',
        att.roomCode,
        att.peerId,
      )
      .toArray()[0];
    if (!current) return;

    const nextPubIp = hasIpv4 ? pubIp : current.public_ip;
    const nextPubPort = hasIpv4 ? pubPort : current.public_port;
    const nextPubIpv6 = hasIpv6 ? pubIpv6 : current.public_ipv6;
    const nextPubIpv6Port = hasIpv6 ? pubIpv6Port : current.public_ipv6_port;
    const nextLocIp = locIp || current.local_ip;
    const nextLocPort = locPort > 0 ? locPort : current.local_udp_port;
    const changed =
      current.public_ip !== nextPubIp ||
      current.public_port !== nextPubPort ||
      current.public_ipv6 !== nextPubIpv6 ||
      current.public_ipv6_port !== nextPubIpv6Port ||
      current.local_ip !== nextLocIp ||
      current.local_udp_port !== nextLocPort;

    this.ctx.storage.sql.exec(
      `UPDATE peers
       SET public_ip = ?, public_port = ?, public_ipv6 = ?, public_ipv6_port = ?, local_ip = ?, local_udp_port = ?, last_seen_ms = ?
       WHERE room_code = ? AND peer_id = ?`,
      nextPubIp,
      nextPubPort,
      nextPubIpv6,
      nextPubIpv6Port,
      nextLocIp,
      nextLocPort,
      Date.now(),
      att.roomCode,
      att.peerId,
    );

    if (changed) {
      const state = this._serializeRoomState(att.roomCode);
      if (state) {
        this._broadcastRoomJson(att.roomCode, {
          type: 'peer_endpoints',
          peers: state.peers,
        });
      }
    }
  }

  _handleLanAnnounce(att, msg) {
    if (!att.roomCode || att.peerId === null) return;
    const peer = this.ctx.storage.sql
      .exec('SELECT virtual_ip, player_name FROM peers WHERE room_code = ? AND peer_id = ?', att.roomCode, att.peerId)
      .toArray()[0];
    if (!peer) return;

    const port = Number(msg.port) || 0;
    const lanWorld =
      port > 0 && port <= 65535
        ? {
            hostPeerId: att.peerId,
            hostIp: peer.virtual_ip,
            port,
            motd: String(msg.motd || `${peer.player_name}'s Minecraft World`).slice(0, 96),
            updatedAt: Date.now(),
          }
        : null;

    this.ctx.storage.sql.exec(
      'UPDATE rooms SET lan_world_json = ? WHERE code = ?',
      lanWorld ? JSON.stringify(lanWorld) : null,
      att.roomCode,
    );

    this._broadcastRoomJson(att.roomCode, {
      type: 'lan_world_updated',
      lanWorld,
    });
  }

  _handleLeave(ws, att) {
    if (!att.roomCode || att.peerId === null) return;
    const { roomCode, peerId } = att;
    ws.serializeAttachment({ roomCode: null, peerId: null });
    this._removePeerFromRoom(roomCode, peerId);
  }

  _removePeerFromRoom(roomCode, peerId) {
    const map = this._roomSockets?.get(roomCode);
    if (map) {
      map.delete(peerId);
      if (map.size === 0) this._roomSockets.delete(roomCode);
    }
    this._lastTouchWrite.delete(`${roomCode}:${peerId}`);

    const room = this._getRoomRow(roomCode);
    if (!room) return;

    this.ctx.storage.sql.exec('DELETE FROM peers WHERE room_code = ? AND peer_id = ?', roomCode, peerId);
    const remainingPeers = this._getPeerRows(roomCode);

    if (remainingPeers.length === 0) {
      this.ctx.storage.sql.exec('DELETE FROM rooms WHERE code = ?', roomCode);
      return;
    }

    let newHostPeerId = room.host_peer_id;
    if (peerId === room.host_peer_id) {
      newHostPeerId = remainingPeers[0].peer_id;
      this.ctx.storage.sql.exec('UPDATE rooms SET host_peer_id = ? WHERE code = ?', newHostPeerId, roomCode);
      this.ctx.storage.sql.exec(
        'UPDATE peers SET is_host = 1 WHERE room_code = ? AND peer_id = ?',
        roomCode,
        newHostPeerId,
      );
      if (room.lan_world_json) {
        try {
          const parsedLan = JSON.parse(room.lan_world_json);
          if (parsedLan.hostPeerId === peerId) {
            this.ctx.storage.sql.exec('UPDATE rooms SET lan_world_json = NULL WHERE code = ?', roomCode);
          }
        } catch {
          // Ignore malformed JSON
        }
      }
    }

    const state = this._serializeRoomState(roomCode);
    if (state) {
      this._broadcastRoomJson(roomCode, {
        type: 'peer_left',
        peerId,
        newHostPeerId,
        room: state,
      });
    }
  }

  _attachSocket(ws, roomCode, peerId) {
    this._ensureSocketIndex();
    ws.serializeAttachment({ roomCode, peerId });
    let map = this._roomSockets.get(roomCode);
    if (!map) {
      map = new Map();
      this._roomSockets.set(roomCode, map);
    }
    map.set(peerId, ws);
  }

  _ensureSocketIndex() {
    if (this._roomSockets !== null) return;
    this._roomSockets = new Map();
    for (const sock of this.ctx.getWebSockets()) {
      const att = sock.deserializeAttachment();
      if (att && att.roomCode && att.peerId !== null) {
        let map = this._roomSockets.get(att.roomCode);
        if (!map) {
          map = new Map();
          this._roomSockets.set(att.roomCode, map);
        }
        map.set(att.peerId, sock);
      }
    }
  }

  _reconcileOrphanPeers() {
    this._ensureSocketIndex();
    const allPeers = this.ctx.storage.sql.exec('SELECT room_code, peer_id FROM peers').toArray();
    for (const row of allPeers) {
      const liveWs = this._roomSockets.get(row.room_code)?.get(row.peer_id);
      if (!liveWs) {
        this._removePeerFromRoom(row.room_code, row.peer_id);
      }
    }
  }

  _touchPeerThrottled(roomCode, peerId, force = false) {
    const key = `${roomCode}:${peerId}`;
    const now = Date.now();
    const last = this._lastTouchWrite.get(key) || 0;
    if (!force && now - last < 10_000) return;
    this._lastTouchWrite.set(key, now);
    this.ctx.storage.sql.exec(
      'UPDATE peers SET last_seen_ms = ? WHERE room_code = ? AND peer_id = ?',
      now,
      roomCode,
      peerId,
    );
  }

  async _ensureCleanupAlarm() {
    const existing = await this.ctx.storage.getAlarm();
    if (existing === null) {
      await this.ctx.storage.setAlarm(Date.now() + 30_000);
    }
  }

  _getRoomRow(code) {
    return this.ctx.storage.sql.exec('SELECT * FROM rooms WHERE code = ?', code).toArray()[0] || null;
  }

  _getPeerRows(roomCode) {
    return this.ctx.storage.sql
      .exec('SELECT * FROM peers WHERE room_code = ? ORDER BY peer_id ASC', roomCode)
      .toArray();
  }

  _serializeRoomState(roomCode) {
    const room = this._getRoomRow(roomCode);
    if (!room) return null;
    const peers = this._getPeerRows(roomCode).map((p) => ({
      peerId: p.peer_id,
      virtualIp: p.virtual_ip,
      playerName: p.player_name,
      isHost: Boolean(p.is_host),
      publicIp: p.public_ip,
      publicPort: p.public_port,
      publicIpv6: p.public_ipv6 || '',
      publicIpv6Port: p.public_ipv6_port || 0,
      localIp: p.local_ip,
      localUdpPort: p.local_udp_port,
      udpRegistered: Boolean((p.public_ip && p.public_port > 0) || (p.public_ipv6 && p.public_ipv6_port > 0)),
    }));

    let lanWorld = null;
    if (room.lan_world_json) {
      try {
        lanWorld = JSON.parse(room.lan_world_json);
      } catch {
        lanWorld = null;
      }
    }

    return {
      roomCode: room.code,
      roomName: room.name,
      hasPassword: Boolean(room.has_password),
      hostPeerId: room.host_peer_id,
      lanWorld,
      peers,
    };
  }

  _broadcastRoomJson(roomCode, obj, excludePeerId = -1) {
    const map = this._roomSockets?.get(roomCode);
    if (!map) return;
    const text = JSON.stringify(obj);
    for (const [peerId, targetWs] of map.entries()) {
      if (peerId === excludePeerId) continue;
      try {
        targetWs.send(text);
      } catch {
        // Ignore broken sockets; cleaned by webSocketClose
      }
    }
  }

  _sendJson(ws, obj) {
    try {
      ws.send(JSON.stringify(obj));
    } catch {
      // Ignore send on closing socket
    }
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    // Pin Durable Object to Asia-Pacific (Vietnam / Singapore / Hong Kong edge)
    const hubId = env.ROOM_HUB.idFromName('hwightlan-apac');
    const stub = env.ROOM_HUB.get(hubId, { locationHint: 'apac' });

    if (url.pathname === '/health' || url.pathname === '/') {
      const health = await stub.getHealth();
      return Response.json(health, {
        headers: {
          'Cache-Control': 'no-store',
          'Access-Control-Allow-Origin': '*',
        },
      });
    }

    if (url.pathname === '/ws') {
      return stub.fetch(request);
    }

    return Response.json({ error: 'Not Found' }, { status: 404 });
  },
};
