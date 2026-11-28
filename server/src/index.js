import http from 'node:http';
import dgram from 'node:dgram';
import { attachWebSocketServer } from './wsServer.js';
import { RoomManager } from './roomManager.js';
import {
  BROADCAST_PEER_ID,
  PacketType,
  SERVER_PEER_ID,
  encodeWirePacket,
  parseWirePacket,
} from './protocol.js';

/**
 * Starts both the HTTP/WebSocket Coordination plane and the UDP NAT-Discovery / Relay plane.
 */
export function createHwightServer(options = {}) {
  const host = options.host ?? process.env.HOST ?? '0.0.0.0';
  const httpPort = Number(options.httpPort ?? process.env.PORT ?? process.env.HTTP_PORT ?? 8080);
  const udpPort = Number(options.udpPort ?? process.env.UDP_PORT ?? 41820);
  const advertisedUdpPort = Number(options.publicUdpPort ?? process.env.PUBLIC_UDP_PORT ?? udpPort);
  const maxPeersPerRoom = Number(options.maxPeersPerRoom ?? process.env.MAX_PEERS_PER_ROOM ?? 16);
  const peerTimeoutMs = Number(options.peerTimeoutMs ?? process.env.PEER_TIMEOUT_MS ?? 45000);
  const quiet = Boolean(options.quiet);

  const log = (...args) => {
    if (!quiet) console.log(new Date().toISOString(), '[HwightLAN]', ...args);
  };

  const rooms = new RoomManager({ maxPeersPerRoom, peerTimeoutMs });
  let relayedPackets = 0;
  let wsRelayedPackets = 0;
  let relayedBytes = 0;
  let udpAvailable = false;

  // 1. HTTP Health & Info Server + WebSocket Signaling & Binary Relay Upgrade
  const httpServer = http.createServer((req, res) => {
    if (req.url === '/health' || req.url === '/') {
      const stats = rooms.getStats();
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(
        JSON.stringify({
          service: 'HwightLAN Coordination & Relay Server',
          version: '2.0.0',
          status: 'ok',
          udpAvailable,
          wsRelayAvailable: true,
          udpPort: udpAvailable ? (udpSocket.address()?.port ?? advertisedUdpPort) : advertisedUdpPort,
          ...stats,
          relayedPackets,
          wsRelayedPackets,
          relayedBytes,
          uptimeSec: Math.floor(process.uptime()),
        }),
      );
      return;
    }
    res.writeHead(404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify({ error: 'Not Found' }));
  });

  attachWebSocketServer(httpServer, '/ws', (ws) => {
    const session = { roomCode: null, peerId: null };

    const handleDisconnect = (reason) => {
      if (!session.roomCode || session.peerId === null) return;
      const code = session.roomCode;
      const pid = session.peerId;
      session.roomCode = null;
      session.peerId = null;

      const result = rooms.leaveRoom(code, pid);
      if (!result) return;
      log(`Peer #${pid} (${result.removed.playerName}) left room ${code} (${reason})`);

      if (!result.roomClosed) {
        rooms.broadcastRoom(result.room, {
          type: 'peer_left',
          peerId: pid,
          newHostPeerId: result.newHostPeerId,
          room: rooms.serializeRoomState(result.room),
        });
      } else {
        log(`Room ${code} closed (empty)`);
      }
    };

    ws.on('message', (raw) => {
      // Fast-path Binary WebSocket Relay (Tier-3 fallback for HTTPS-only hosts / strict 4G NAT)
      if (Buffer.isBuffer(raw)) {
        if (!session.roomCode || session.peerId === null) return;
        const pkt = parseWirePacket(raw);
        if (!pkt || pkt.srcPeerId !== session.peerId) return;

        const room = rooms.roomsByCode.get(session.roomCode);
        if (!room || room.hash !== (pkt.roomHash >>> 0)) return;
        const sender = room.peers.get(session.peerId);
        if (!sender) return;
        sender.lastSeenMs = Date.now();

        if (pkt.dstPeerId === BROADCAST_PEER_ID) {
          for (const target of room.peers.values()) {
            if (target.peerId === session.peerId) continue;
            if (target.ws && !target.ws.closed) {
              target.ws.sendBinary(raw);
              wsRelayedPackets++;
              relayedBytes += raw.length;
            }
          }
        } else {
          const target = room.peers.get(pkt.dstPeerId);
          if (target && target.ws && !target.ws.closed) {
            target.ws.sendBinary(raw);
            wsRelayedPackets++;
            relayedBytes += raw.length;
          }
        }
        return;
      }

      let msg;
      try {
        msg = JSON.parse(typeof raw === 'string' ? raw : raw.toString('utf8'));
      } catch {
        ws.sendJson({ type: 'error', code: 'BAD_JSON', message: 'Invalid JSON payload' });
        return;
      }

      const activeUdpPort = advertisedUdpPort || (udpAvailable ? udpSocket.address()?.port : 0) || udpPort;

      switch (msg.type) {
        case 'create_room': {
          handleDisconnect('switching_room');
          try {
            const { room, peer } = rooms.createRoom({
              roomName: msg.roomName,
              password: msg.password,
              playerName: msg.playerName,
              ws,
              localIp: msg.localIp,
              localUdpPort: msg.localUdpPort,
            });
            session.roomCode = room.code;
            session.peerId = peer.peerId;
            log(`Room ${room.code} ("${room.name}") created by ${peer.playerName} (${peer.virtualIp})`);

            ws.sendJson({
              type: 'room_joined',
              isHost: true,
              peerId: peer.peerId,
              virtualIp: peer.virtualIp,
              subnetMask: 24,
              sessionKey: room.sessionKey,
              udpPort: activeUdpPort,
              room: rooms.serializeRoomState(room),
            });
          } catch (err) {
            ws.sendJson({ type: 'error', code: err.message, message: 'Không thể tạo phòng mới' });
          }
          break;
        }

        case 'join_room': {
          handleDisconnect('switching_room');
          const res = rooms.joinRoom({
            roomCode: msg.roomCode,
            password: msg.password,
            playerName: msg.playerName,
            ws,
            localIp: msg.localIp,
            localUdpPort: msg.localUdpPort,
          });
          if (res.error) {
            ws.sendJson({ type: 'error', code: res.error, message: res.message });
            return;
          }

          const { room, peer } = res;
          session.roomCode = room.code;
          session.peerId = peer.peerId;
          log(`Peer #${peer.peerId} (${peer.playerName}, ${peer.virtualIp}) joined room ${room.code}`);

          ws.sendJson({
            type: 'room_joined',
            isHost: false,
            peerId: peer.peerId,
            virtualIp: peer.virtualIp,
            subnetMask: 24,
            sessionKey: room.sessionKey,
            udpPort: activeUdpPort,
            room: rooms.serializeRoomState(room),
          });

          rooms.broadcastRoom(
            room,
            {
              type: 'peer_joined',
              peer: rooms.serializePeer(peer),
              room: rooms.serializeRoomState(room),
            },
            peer.peerId,
          );
          break;
        }

        case 'lan_announce': {
          if (!session.roomCode || session.peerId === null) return;
          const room = rooms.updateLanWorld(session.roomCode, session.peerId, {
            port: msg.port,
            motd: msg.motd,
          });
          if (!room) return;
          log(`Room ${room.code} LAN world updated:`, room.lanWorld);
          rooms.broadcastRoom(room, {
            type: 'lan_world_updated',
            lanWorld: room.lanWorld,
          });
          break;
        }

        case 'update_endpoint': {
          // Peer reports its STUN-discovered Public NAT ip:port over WebSocket (enables P2P even on HTTPS-only servers!)
          if (!session.roomCode || session.peerId === null) return;
          const room = rooms.roomsByCode.get(session.roomCode);
          if (!room) return;
          const pubIp = String(msg.publicIp || '').trim();
          const pubPort = Number(msg.publicPort) || 0;
          const locIp = String(msg.localIp || '').trim();
          const locPort = Number(msg.localUdpPort) || 0;
          if (!pubIp || pubPort <= 0 || pubPort > 65535) return;

          const updated = rooms.updatePeerUdpEndpoint(room.hash, session.peerId, pubIp, pubPort, locIp, locPort);
          if (updated && updated.changed) {
            log(`STUN/WS endpoint for room ${room.code} peer #${session.peerId} -> ${pubIp}:${pubPort}`);
            rooms.broadcastRoom(room, {
              type: 'peer_endpoints',
              peers: [...room.peers.values()].map((p) => rooms.serializePeer(p)),
            });
          }
          break;
        }

        case 'heartbeat': {
          if (session.roomCode && session.peerId !== null) {
            rooms.touchPeer(session.roomCode, session.peerId);
          }
          ws.sendJson({ type: 'heartbeat_ack', ts: msg.ts || Date.now() });
          break;
        }

        case 'leave_room': {
          handleDisconnect('user_leave');
          ws.sendJson({ type: 'room_left' });
          break;
        }

        default: {
          ws.sendJson({ type: 'error', code: 'UNKNOWN_TYPE', message: `Unsupported message: ${msg.type}` });
        }
      }
    });

    ws.on('close', () => handleDisconnect('ws_closed'));
    ws.on('error', () => handleDisconnect('ws_error'));
  });

  // 2. UDP STUN-like Endpoint Discovery & Zero-Inspection Relay Plane
  const udpSocket = dgram.createSocket('udp4');

  udpSocket.on('message', (msg, rinfo) => {
    const pkt = parseWirePacket(msg);
    if (!pkt) return;

    const { type, roomHash, srcPeerId, dstPeerId, payload } = pkt;

    // 2.0 Zero-Config LAN Auto-Discovery (responds to UDP Broadcast DISCOVER 0x0A)
    if (type === PacketType.DISCOVER) {
      const activeHttpPort = httpServer.address()?.port ?? httpPort;
      const activeUdpPort = advertisedUdpPort || udpSocket.address()?.port || udpPort;
      const ackPayload = Buffer.from(
        JSON.stringify({
          service: 'HwightLAN',
          httpPort: activeHttpPort,
          udpPort: activeUdpPort,
          wsPath: '/ws',
          activeRooms: rooms.roomsByCode.size,
        }),
        'utf8',
      );
      const ackFrame = encodeWirePacket({
        type: PacketType.DISCOVER_ACK,
        roomHash: 0,
        srcPeerId: SERVER_PEER_ID,
        dstPeerId: srcPeerId,
        payload: ackPayload,
      });
      udpSocket.send(ackFrame, rinfo.port, rinfo.address);
      return;
    }

    // 2a. Peer NAT registration (discovers public ip:port seen by the server)
    if (type === PacketType.REGISTER) {
      let localIp = '';
      let localUdpPort = 0;
      if (payload.length > 0) {
        try {
          const info = JSON.parse(payload.toString('utf8'));
          localIp = info.localIp || '';
          localUdpPort = Number(info.localUdpPort) || 0;
        } catch {
          // Ignore optional payload parse error
        }
      }

      const updated = rooms.updatePeerUdpEndpoint(
        roomHash,
        srcPeerId,
        rinfo.address,
        rinfo.port,
        localIp,
        localUdpPort,
      );
      if (!updated) return;

      // Reply REGISTER_ACK with observed external endpoint
      const ackPayload = Buffer.from(
        JSON.stringify({ publicIp: rinfo.address, publicPort: rinfo.port }),
        'utf8',
      );
      const ackFrame = encodeWirePacket({
        type: PacketType.REGISTER_ACK,
        roomHash,
        srcPeerId: SERVER_PEER_ID,
        dstPeerId: srcPeerId,
        payload: ackPayload,
      });
      udpSocket.send(ackFrame, rinfo.port, rinfo.address);

      if (updated.changed) {
        log(
          `UDP endpoint for room ${updated.room.code} peer #${srcPeerId} -> ${rinfo.address}:${rinfo.port}`,
        );
        rooms.broadcastRoom(updated.room, {
          type: 'peer_endpoints',
          peers: [...updated.room.peers.values()].map((p) => rooms.serializePeer(p)),
        });
      }
      return;
    }

    // 2b. Relayed encrypted IPv4 data / LAN beacon / Ping-Pong fallback
    if (
      type === PacketType.DATA_RELAY ||
      type === PacketType.LAN_BEACON ||
      type === PacketType.PING ||
      type === PacketType.PONG
    ) {
      const room = rooms.roomsByHash.get(roomHash >>> 0);
      if (!room) return;
      const sender = room.peers.get(srcPeerId);
      if (!sender) return;

      // Refresh sender NAT mapping dynamically on every packet (handles NAT rebinding!)
      sender.publicIp = rinfo.address;
      sender.publicPort = rinfo.port;
      sender.lastSeenMs = Date.now();

      if (dstPeerId === BROADCAST_PEER_ID) {
        for (const target of room.peers.values()) {
          if (target.peerId === srcPeerId) continue;
          if (!target.publicIp || !target.publicPort) continue;
          udpSocket.send(msg, target.publicPort, target.publicIp);
          relayedPackets++;
          relayedBytes += msg.length;
        }
      } else {
        const target = room.peers.get(dstPeerId);
        if (!target || !target.publicIp || !target.publicPort) return;
        udpSocket.send(msg, target.publicPort, target.publicIp);
        relayedPackets++;
        relayedBytes += msg.length;
      }
    }
  });

  udpSocket.on('error', (err) => {
    log('UDP socket error:', err.message);
  });

  // 3. Periodic Stale Peer Eviction Timer
  const reaperInterval = setInterval(() => {
    const stale = rooms.pruneStalePeers(Date.now());
    for (const item of stale) {
      log(`Evicting stale peer #${item.peerId} from room ${item.roomCode}`);
      item.ws?.close(4000, 'Heartbeat timeout');
    }
  }, 15000);
  reaperInterval.unref();

  return {
    rooms,
    httpServer,
    udpSocket,
    async start() {
      await new Promise((resolve, reject) => {
        httpServer.once('error', reject);
        httpServer.listen(httpPort, host, () => {
          httpServer.off('error', reject);
          resolve();
        });
      });

      try {
        await new Promise((resolve, reject) => {
          udpSocket.once('error', reject);
          udpSocket.bind(udpPort, host, () => {
            udpSocket.off('error', reject);
            resolve();
          });
        });
        udpAvailable = true;
      } catch (err) {
        udpAvailable = false;
        log(`UDP bind skipped (${err.message}); WSS Binary Relay remains fully active.`);
      }

      const actualHttp = httpServer.address();
      const actualUdpPort = udpAvailable ? udpSocket.address().port : advertisedUdpPort;
      log(`HTTP/WS Coordination & Binary Relay listening on ws://${host}:${actualHttp.port}/ws`);
      if (udpAvailable) {
        log(`UDP NAT-Discovery & Relay listening on udp://${host}:${actualUdpPort}`);
      }
      return { httpPort: actualHttp.port, udpPort: actualUdpPort };
    },
    async stop() {
      clearInterval(reaperInterval);
      for (const room of rooms.roomsByCode.values()) {
        for (const peer of room.peers.values()) {
          peer.ws?.close(1001, 'Server shutting down');
        }
      }
      await Promise.all([
        new Promise((resolve) => httpServer.close(() => resolve())),
        udpAvailable ? new Promise((resolve) => udpSocket.close(() => resolve())) : Promise.resolve(),
      ]);
    },
  };
}

// Run directly when executed as entry point
const isMain = process.argv[1] && import.meta.url.endsWith(process.argv[1].replace(/\\/g, '/'));
if (isMain) {
  const server = createHwightServer();
  server.start().catch((err) => {
    console.error('Failed to start HwightLAN Server:', err);
    process.exit(1);
  });

  const shutdown = async () => {
    await server.stop();
    process.exit(0);
  };
  process.on('SIGINT', shutdown);
  process.on('SIGTERM', shutdown);
}
