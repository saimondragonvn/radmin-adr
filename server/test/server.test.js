import test from 'node:test';
import assert from 'node:assert/strict';
import dgram from 'node:dgram';
import { createHwightServer } from '../src/index.js';
import {
  BROADCAST_PEER_ID,
  PacketType,
  SERVER_PEER_ID,
  computeRoomHash,
  encodeWirePacket,
  parseWirePacket,
} from '../src/protocol.js';

function waitForMessage(ws, predicate, timeoutMs = 4000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('WS message timeout')), timeoutMs);
    const handler = (event) => {
      const data = JSON.parse(event.data);
      if (predicate(data)) {
        clearTimeout(timer);
        ws.removeEventListener('message', handler);
        resolve(data);
      }
    };
    ws.addEventListener('message', handler);
  });
}

function connectWs(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    ws.addEventListener('open', () => resolve(ws), { once: true });
    ws.addEventListener('error', (err) => reject(err), { once: true });
  });
}

test('HwightLAN Server: Room creation, IP allocation, password check, UDP NAT register & Relay forwarding', async () => {
  const server = createHwightServer({ host: '127.0.0.1', httpPort: 0, udpPort: 0, publicUdpPort: 0, quiet: true });
  const { httpPort, udpPort } = await server.start();
  const wsUrl = `ws://127.0.0.1:${httpPort}/ws`;

  const hostWs = await connectWs(wsUrl);
  const clientWs = await connectWs(wsUrl);
  const udpHost = dgram.createSocket('udp4');
  const udpClient = dgram.createSocket('udp4');

  try {
    // 1. Host creates password-protected room
    const hostJoinedPromise = waitForMessage(hostWs, (m) => m.type === 'room_joined');
    hostWs.send(JSON.stringify({
      type: 'create_room',
      roomName: 'Survival SMP',
      password: 'mc123',
      playerName: 'SteveHost',
    }));
    const hostJoined = await hostJoinedPromise;

    assert.equal(hostJoined.isHost, true);
    assert.equal(hostJoined.peerId, 1);
    assert.equal(hostJoined.virtualIp, '10.66.0.1');
    assert.equal(hostJoined.room.roomCode.length, 6);
    assert.ok(hostJoined.sessionKey.length > 30);

    const roomCode = hostJoined.room.roomCode;
    const roomHash = computeRoomHash(roomCode);

    // 2. Wrong password rejected
    const wrongPwPromise = waitForMessage(clientWs, (m) => m.type === 'error');
    clientWs.send(JSON.stringify({
      type: 'join_room',
      roomCode,
      password: 'wrong',
      playerName: 'AlexClient',
    }));
    const wrongPw = await wrongPwPromise;
    assert.equal(wrongPw.code, 'INVALID_PASSWORD');

    // 3. Correct password assigns 10.66.0.2 and shares exact same sessionKey
    const clientJoinedPromise = waitForMessage(clientWs, (m) => m.type === 'room_joined');
    const hostNotifiedPromise = waitForMessage(hostWs, (m) => m.type === 'peer_joined');
    clientWs.send(JSON.stringify({
      type: 'join_room',
      roomCode,
      password: 'mc123',
      playerName: 'AlexClient',
    }));
    const [clientJoined, hostNotified] = await Promise.all([clientJoinedPromise, hostNotifiedPromise]);

    assert.equal(clientJoined.isHost, false);
    assert.equal(clientJoined.peerId, 2);
    assert.equal(clientJoined.virtualIp, '10.66.0.2');
    assert.equal(clientJoined.sessionKey, hostJoined.sessionKey);
    assert.equal(hostNotified.peer.virtualIp, '10.66.0.2');

    // 4. Both peers register UDP endpoints and receive REGISTER_ACK
    await Promise.all([
      new Promise((res) => udpHost.bind(0, '127.0.0.1', res)),
      new Promise((res) => udpClient.bind(0, '127.0.0.1', res)),
    ]);

    const hostAckPromise = new Promise((res) => udpHost.once('message', (buf) => res(parseWirePacket(buf))));
    const clientAckPromise = new Promise((res) => udpClient.once('message', (buf) => res(parseWirePacket(buf))));

    udpHost.send(
      encodeWirePacket({ type: PacketType.REGISTER, roomHash, srcPeerId: 1, dstPeerId: SERVER_PEER_ID }),
      udpPort,
      '127.0.0.1',
    );
    udpClient.send(
      encodeWirePacket({ type: PacketType.REGISTER, roomHash, srcPeerId: 2, dstPeerId: SERVER_PEER_ID }),
      udpPort,
      '127.0.0.1',
    );

    const [hostAck, clientAck] = await Promise.all([hostAckPromise, clientAckPromise]);
    assert.equal(hostAck.type, PacketType.REGISTER_ACK);
    assert.equal(clientAck.type, PacketType.REGISTER_ACK);

    // 5. Client sends DATA_RELAY packet to Host (10.66.0.1) via Relay Server
    const fakeEncryptedIpPacket = Buffer.from('MINECRAFT_TCP_SYN_ENCRYPTED_BYTES');
    const hostRecvRelayPromise = new Promise((res) => udpHost.once('message', (buf) => res(parseWirePacket(buf))));
    udpClient.send(
      encodeWirePacket({
        type: PacketType.DATA_RELAY,
        flags: 1,
        roomHash,
        srcPeerId: 2,
        dstPeerId: 1,
        payload: fakeEncryptedIpPacket,
      }),
      udpPort,
      '127.0.0.1',
    );
    const relayed = await hostRecvRelayPromise;
    assert.equal(relayed.type, PacketType.DATA_RELAY);
    assert.equal(relayed.srcPeerId, 2);
    assert.equal(relayed.dstPeerId, 1);
    assert.deepEqual(relayed.payload, fakeEncryptedIpPacket);

    // 6. Host broadcasts Minecraft LAN_BEACON to all peers (0xFF)
    const lanPayload = Buffer.from('[MOTD]SteveHost - Survival[/MOTD][AD]54321[/AD]');
    const clientRecvBeaconPromise = new Promise((res) => udpClient.once('message', (buf) => res(parseWirePacket(buf))));
    udpHost.send(
      encodeWirePacket({
        type: PacketType.LAN_BEACON,
        roomHash,
        srcPeerId: 1,
        dstPeerId: BROADCAST_PEER_ID,
        payload: lanPayload,
      }),
      udpPort,
      '127.0.0.1',
    );
    const beacon = await clientRecvBeaconPromise;
    assert.equal(beacon.type, PacketType.LAN_BEACON);
    assert.equal(beacon.payload.toString('utf8'), '[MOTD]SteveHost - Survival[/MOTD][AD]54321[/AD]');

    // 7. Host announces LAN world via WebSocket for 1-tap Direct Connection
    const clientLanUpdatePromise = waitForMessage(clientWs, (m) => m.type === 'lan_world_updated');
    hostWs.send(JSON.stringify({ type: 'lan_announce', port: 54321, motd: 'Survival SMP' }));
    const lanUpdate = await clientLanUpdatePromise;
    assert.equal(lanUpdate.lanWorld.hostIp, '10.66.0.1');
    assert.equal(lanUpdate.lanWorld.port, 54321);

    // 8. Zero-Config UDP Auto-Discovery (DISCOVER -> DISCOVER_ACK)
    const discoverAckPromise = new Promise((res) => udpClient.once('message', (buf) => res(parseWirePacket(buf))));
    udpClient.send(
      encodeWirePacket({
        type: PacketType.DISCOVER,
        roomHash: 0,
        srcPeerId: 0,
        dstPeerId: SERVER_PEER_ID,
      }),
      udpPort,
      '127.0.0.1',
    );
    const discoverAck = await discoverAckPromise;
    assert.equal(discoverAck.type, PacketType.DISCOVER_ACK);
    const discInfo = JSON.parse(discoverAck.payload.toString('utf8'));
    assert.equal(discInfo.service, 'HwightLAN');
    assert.equal(discInfo.httpPort, httpPort);
    assert.equal(discInfo.udpPort, udpPort);

    // 9. STUN-discovered NAT endpoint update over WebSocket
    const stunBroadcastPromise = waitForMessage(clientWs, (m) => m.type === 'peer_endpoints');
    hostWs.send(JSON.stringify({
      type: 'update_endpoint',
      publicIp: '113.160.10.25',
      publicPort: 51234,
      localIp: '192.168.1.50',
      localUdpPort: 51234,
    }));
    const stunUpdate = await stunBroadcastPromise;
    const updatedHost = stunUpdate.peers.find((p) => p.peerId === 1);
    assert.equal(updatedHost.publicIp, '113.160.10.25');
    assert.equal(updatedHost.publicPort, 51234);

    // 10. Tier-3 Binary WebSocket Relay (works over HTTPS port 443 with zero UDP ports!)
    const wsBinaryRecvPromise = new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('WS binary relay timeout')), 3000);
      const handler = async (ev) => {
        if (typeof ev.data === 'string') return;
        clearTimeout(timer);
        hostWs.removeEventListener('message', handler);
        const ab = ev.data instanceof Blob ? await ev.data.arrayBuffer() : ev.data;
        resolve(parseWirePacket(Buffer.from(ab)));
      };
      hostWs.addEventListener('message', handler);
    });
    const wsRelayPayload = Buffer.from('AES_GCM_MINECRAFT_VIA_WSS_443');
    clientWs.send(
      encodeWirePacket({
        type: PacketType.DATA_RELAY,
        flags: 1,
        roomHash,
        srcPeerId: 2,
        dstPeerId: 1,
        payload: wsRelayPayload,
      }),
    );
    const wsRelayed = await wsBinaryRecvPromise;
    assert.equal(wsRelayed.type, PacketType.DATA_RELAY);
    assert.equal(wsRelayed.srcPeerId, 2);
    assert.equal(wsRelayed.dstPeerId, 1);
    assert.deepEqual(wsRelayed.payload, wsRelayPayload);
  } finally {
    hostWs.close();
    clientWs.close();
    udpHost.close();
    udpClient.close();
    await server.stop();
  }
});
