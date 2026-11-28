import test from 'node:test';
import assert from 'node:assert/strict';
import { computeRoomHash, parseWireHeader } from '../src/protocol.js';

function buildWireFrame({ type, flags = 1, roomHash, srcPeerId, dstPeerId, payload }) {
  const bytes = new Uint8Array(12 + payload.length);
  const view = new DataView(bytes.buffer);
  bytes[0] = 0x48; // 'H'
  bytes[1] = 0x57; // 'W'
  bytes[2] = type;
  bytes[3] = flags;
  view.setUint32(4, roomHash >>> 0, false);
  bytes[8] = srcPeerId;
  bytes[9] = dstPeerId;
  view.setUint16(10, payload.length, false);
  bytes.set(payload, 12);
  return bytes;
}

function waitForJson(ws, predicate, timeoutMs = 5000) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('WS JSON timeout')), timeoutMs);
    const onMsg = (ev) => {
      if (typeof ev.data !== 'string') return;
      const obj = JSON.parse(ev.data);
      if (predicate(obj)) {
        clearTimeout(timer);
        ws.removeEventListener('message', onMsg);
        resolve(obj);
      }
    };
    ws.addEventListener('message', onMsg);
  });
}

function connectWs(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    ws.binaryType = 'arraybuffer';
    ws.addEventListener('open', () => resolve(ws), { once: true });
    ws.addEventListener('error', (err) => reject(err), { once: true });
  });
}

test('Cloudflare Worker protocol hash & binary header match Kotlin/Node.js', () => {
  const hash = computeRoomHash('HW7K2P');
  const frame = buildWireFrame({
    type: 0x08,
    roomHash: hash,
    srcPeerId: 2,
    dstPeerId: 1,
    payload: new TextEncoder().encode('TEST_PAYLOAD'),
  });
  const parsed = parseWireHeader(frame.buffer);
  assert.ok(parsed);
  assert.equal(parsed.type, 0x08);
  assert.equal(parsed.roomHash, hash);
  assert.equal(parsed.srcPeerId, 2);
  assert.equal(parsed.dstPeerId, 1);
  assert.equal(parsed.payloadLen, 12);
});

test('Live Cloudflare Worker (when WORKER_URL is set): Room, STUN endpoint & WSS Binary Relay', async (t) => {
  const baseUrl = process.env.WORKER_URL;
  if (!baseUrl) {
    t.skip('Set WORKER_URL=http://127.0.0.1:8787 to run live wrangler dev integration test');
    return;
  }

  const healthRes = await fetch(`${baseUrl}/health`);
  assert.equal(healthRes.status, 200);
  const health = await healthRes.json();
  assert.equal(health.status, 'ok');
  assert.equal(health.wsRelayAvailable, true);

  const wsUrl = baseUrl.replace(/^http/, 'ws') + '/ws';
  const hostWs = await connectWs(wsUrl);
  const clientWs = await connectWs(wsUrl);

  try {
    const hostJoinedP = waitForJson(hostWs, (m) => m.type === 'room_joined');
    hostWs.send(JSON.stringify({ type: 'create_room', roomName: 'CF Edge SMP', password: 'cf1', playerName: 'HostCF' }));
    const hostJoined = await hostJoinedP;
    assert.equal(hostJoined.virtualIp, '10.66.0.1');
    const roomCode = hostJoined.room.roomCode;

    const wrongPwP = waitForJson(clientWs, (m) => m.type === 'error');
    clientWs.send(JSON.stringify({ type: 'join_room', roomCode, password: 'bad', playerName: 'ClientCF' }));
    assert.equal((await wrongPwP).code, 'INVALID_PASSWORD');

    const clientJoinedP = waitForJson(clientWs, (m) => m.type === 'room_joined');
    clientWs.send(JSON.stringify({ type: 'join_room', roomCode, password: 'cf1', playerName: 'ClientCF' }));
    const clientJoined = await clientJoinedP;
    assert.equal(clientJoined.virtualIp, '10.66.0.2');
    assert.equal(clientJoined.sessionKey, hostJoined.sessionKey);

    // STUN endpoint sharing over WSS
    const epBroadcastP = waitForJson(clientWs, (m) => m.type === 'peer_endpoints');
    hostWs.send(JSON.stringify({ type: 'update_endpoint', publicIp: '14.161.20.9', publicPort: 45123 }));
    const epBroadcast = await epBroadcastP;
    assert.equal(epBroadcast.peers.find((p) => p.peerId === 1).publicIp, '14.161.20.9');

    // Binary WebSocket Relay frame forwarding
    const binRecvP = new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('Binary relay timeout')), 4000);
      const handler = (ev) => {
        if (typeof ev.data === 'string') return;
        clearTimeout(timer);
        hostWs.removeEventListener('message', handler);
        resolve(ev.data);
      };
      hostWs.addEventListener('message', handler);
    });
    const roomHash = computeRoomHash(roomCode);
    const payload = new TextEncoder().encode('MINECRAFT_VIA_CLOUDFLARE_DO');
    clientWs.send(buildWireFrame({ type: 0x08, roomHash, srcPeerId: 2, dstPeerId: 1, payload }));
    const relayedBuf = await binRecvP;
    const hdr = parseWireHeader(relayedBuf);
    assert.equal(hdr.srcPeerId, 2);
    assert.equal(hdr.dstPeerId, 1);
    assert.equal(new TextDecoder().decode(new Uint8Array(relayedBuf, 12)), 'MINECRAFT_VIA_CLOUDFLARE_DO');
  } finally {
    hostWs.close();
    clientWs.close();
  }
});
