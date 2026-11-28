import crypto from 'node:crypto';
import { EventEmitter } from 'node:events';

const WS_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';

/**
 * Lightweight, zero-dependency RFC 6455 WebSocket connection wrapper.
 * Supports text/binary frames, fragmented messages, ping/pong, and clean close handshakes.
 */
export class WsConnection extends EventEmitter {
  constructor(socket, req) {
    super();
    this.socket = socket;
    this.req = req;
    this.remoteAddress = req.socket.remoteAddress || 'unknown';
    this.closed = false;
    this._buffer = Buffer.alloc(0);
    this._fragmentOpcode = 0;
    this._fragments = [];

    socket.setNoDelay(true);
    socket.on('data', (chunk) => this._onData(chunk));
    socket.on('error', (err) => {
      this.emit('error', err);
      this._markClosed(1006, err.message);
    });
    socket.on('close', () => this._markClosed(1006, 'Socket closed'));
  }

  sendJson(obj) {
    this.sendText(JSON.stringify(obj));
  }

  sendText(text) {
    if (this.closed || !this.socket.writable) return;
    const payload = Buffer.from(text, 'utf8');
    this._writeFrame(0x01, payload);
  }

  sendBinary(buffer) {
    if (this.closed || !this.socket.writable) return;
    const payload = Buffer.isBuffer(buffer) ? buffer : Buffer.from(buffer);
    this._writeFrame(0x02, payload);
  }

  ping(payload = Buffer.alloc(0)) {
    if (this.closed || !this.socket.writable) return;
    this._writeFrame(0x09, payload);
  }

  close(code = 1000, reason = '') {
    if (this.closed) return;
    const reasonBuf = Buffer.from(reason, 'utf8');
    const payload = Buffer.allocUnsafe(2 + reasonBuf.length);
    payload.writeUInt16BE(code, 0);
    reasonBuf.copy(payload, 2);
    if (this.socket.writable) {
      this._writeFrame(0x08, payload);
      this.socket.end();
    }
    this._markClosed(code, reason);
  }

  _writeFrame(opcode, payload) {
    const len = payload.length;
    let header;
    if (len < 126) {
      header = Buffer.allocUnsafe(2);
      header[0] = 0x80 | (opcode & 0x0f);
      header[1] = len;
    } else if (len < 65536) {
      header = Buffer.allocUnsafe(4);
      header[0] = 0x80 | (opcode & 0x0f);
      header[1] = 126;
      header.writeUInt16BE(len, 2);
    } else {
      header = Buffer.allocUnsafe(10);
      header[0] = 0x80 | (opcode & 0x0f);
      header[1] = 127;
      header.writeBigUInt64BE(BigInt(len), 2);
    }
    try {
      this.socket.write(Buffer.concat([header, payload]));
    } catch {
      this._markClosed(1006, 'Write failed');
    }
  }

  _onData(chunk) {
    this._buffer = this._buffer.length === 0 ? chunk : Buffer.concat([this._buffer, chunk]);

    // Protect server against oversized frames (128 KB limit for signaling + tunneled IPv4)
    if (this._buffer.length > 131072) {
      this.close(1009, 'Message too large');
      return;
    }

    while (this._buffer.length >= 2) {
      const b0 = this._buffer[0];
      const b1 = this._buffer[1];
      const fin = (b0 & 0x80) !== 0;
      const opcode = b0 & 0x0f;
      const masked = (b1 & 0x80) !== 0;
      let payloadLen = b1 & 0x7f;
      let offset = 2;

      if (payloadLen === 126) {
        if (this._buffer.length < 4) return;
        payloadLen = this._buffer.readUInt16BE(2);
        offset = 4;
      } else if (payloadLen === 127) {
        if (this._buffer.length < 10) return;
        const bigLen = this._buffer.readBigUInt64BE(2);
        if (bigLen > 65536n) {
          this.close(1009, 'Frame too large');
          return;
        }
        payloadLen = Number(bigLen);
        offset = 10;
      }

      const maskLen = masked ? 4 : 0;
      const frameEnd = offset + maskLen + payloadLen;
      if (this._buffer.length < frameEnd) return;

      let payload = this._buffer.subarray(offset + maskLen, frameEnd);
      if (masked) {
        const maskKey = this._buffer.subarray(offset, offset + 4);
        const unmasked = Buffer.allocUnsafe(payloadLen);
        for (let i = 0; i < payloadLen; i++) {
          unmasked[i] = payload[i] ^ maskKey[i & 3];
        }
        payload = unmasked;
      }

      this._buffer = this._buffer.subarray(frameEnd);
      this._handleFrame(fin, opcode, payload);
    }
  }

  _handleFrame(fin, opcode, payload) {
    // Control frames
    if (opcode === 0x08) {
      const code = payload.length >= 2 ? payload.readUInt16BE(0) : 1000;
      const reason = payload.length > 2 ? payload.subarray(2).toString('utf8') : '';
      this.close(code, reason);
      return;
    }
    if (opcode === 0x09) {
      this._writeFrame(0x0a, payload); // Pong
      return;
    }
    if (opcode === 0x0a) {
      this.emit('pong', payload);
      return;
    }

    // Data frames (text=0x01, binary=0x02, continuation=0x00)
    if (opcode === 0x01 || opcode === 0x02) {
      if (fin) {
        this.emit('message', opcode === 0x01 ? payload.toString('utf8') : payload);
      } else {
        this._fragmentOpcode = opcode;
        this._fragments = [payload];
      }
    } else if (opcode === 0x00) {
      this._fragments.push(payload);
      if (fin) {
        const full = Buffer.concat(this._fragments);
        const origOpcode = this._fragmentOpcode;
        this._fragments = [];
        this._fragmentOpcode = 0;
        this.emit('message', origOpcode === 0x01 ? full.toString('utf8') : full);
      }
    }
  }

  _markClosed(code, reason) {
    if (this.closed) return;
    this.closed = true;
    this.emit('close', code, reason);
  }
}

/**
 * Attaches RFC 6455 upgrade handler to a Node http.Server.
 */
export function attachWebSocketServer(httpServer, path, onConnection) {
  httpServer.on('upgrade', (req, socket) => {
    const urlPath = (req.url || '/').split('?')[0];
    if (urlPath !== path) {
      socket.write('HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    const wsKey = req.headers['sec-websocket-key'];
    const upgradeHeader = (req.headers.upgrade || '').toLowerCase();
    if (!wsKey || upgradeHeader !== 'websocket') {
      socket.write('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
      socket.destroy();
      return;
    }

    const acceptKey = crypto
      .createHash('sha1')
      .update(wsKey + WS_GUID)
      .digest('base64');

    const responseHeaders = [
      'HTTP/1.1 101 Switching Protocols',
      'Upgrade: websocket',
      'Connection: Upgrade',
      `Sec-WebSocket-Accept: ${acceptKey}`,
      '\r\n',
    ].join('\r\n');

    socket.write(responseHeaders);
    const conn = new WsConnection(socket, req);
    onConnection(conn, req);
  });
}
