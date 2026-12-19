import crypto from 'node:crypto';
import type http from 'node:http';
import type net from 'node:net';
import type { KernelEventEnvelope, KernelEventType } from '../protocol/types.ts';
import type { DiagnosticsLogger } from '../diagnostics/logger.ts';
import type { TokenManager } from './auth.ts';

const WS_MAGIC_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const MAX_FRAME_PAYLOAD_BYTES = 1024 * 1024; // 1 MiB safety cap (per frame AND per fragmented message)
const MAX_CONTROL_PAYLOAD_BYTES = 125; // RFC 6455 §5.5
const MAX_SOCKET_BACKPRESSURE_BYTES = 4 * 1024 * 1024; // 4 MiB write buffer safety cap
const DEFAULT_HEARTBEAT_INTERVAL_MS = 30_000;

const OPCODE_CONTINUATION = 0x0;
const OPCODE_TEXT = 0x1;
const OPCODE_CLOSE = 0x8;
const OPCODE_PING = 0x9;
const OPCODE_PONG = 0xa;

export interface WsClientConnection {
  readonly id: string;
  sendEnvelope<TPayload>(envelope: KernelEventEnvelope<TPayload>): void;
  close(code?: number, reason?: string): void;
}

class Rfc6455Client implements WsClientConnection {
  public readonly id: string;
  private readonly socket: net.Socket;
  private readonly onTextMessage: (client: WsClientConnection, text: string) => void;
  private readonly onClose: (client: WsClientConnection) => void;
  private buffer: Buffer = Buffer.alloc(0);
  private fragmentedOpcode: number | null = null;
  private fragmentedChunks: Buffer[] = [];
  private fragmentedBytes = 0;
  private closed = false;
  private alive = true;

  constructor(
    id: string,
    socket: net.Socket,
    onTextMessage: (client: WsClientConnection, text: string) => void,
    onClose: (client: WsClientConnection) => void
  ) {
    this.id = id;
    this.socket = socket;
    this.onTextMessage = onTextMessage;
    this.onClose = onClose;

    this.socket.on('data', (chunk: Buffer) => this.handleData(chunk));
    this.socket.on('close', () => this.handleSocketClosed());
    this.socket.on('error', () => this.handleSocketClosed());
  }

  public isClosed(): boolean {
    return this.closed || this.socket.destroyed;
  }

  public consumeInitialHead(initialHead: Buffer): void {
    if (initialHead.length > 0 && !this.closed) {
      this.handleData(initialHead);
    }
  }

  public checkHeartbeat(): void {
    if (this.closed || this.socket.destroyed) {
      this.handleSocketClosed();
      return;
    }
    if (!this.alive) {
      this.terminate();
      return;
    }
    this.alive = false;
    this.writeFrame(OPCODE_PING, Buffer.alloc(0));
  }

  public sendEnvelope<TPayload>(envelope: KernelEventEnvelope<TPayload>): void {
    if (this.closed || this.socket.destroyed) {
      return;
    }
    const payload = Buffer.from(JSON.stringify(envelope), 'utf8');
    this.writeFrame(OPCODE_TEXT, payload);
  }

  public close(code = 1000, reason = ''): void {
    if (this.closed) {
      return;
    }
    this.closed = true;
    this.fragmentedOpcode = null;
    this.fragmentedChunks = [];
    this.fragmentedBytes = 0;
    this.buffer = Buffer.alloc(0);
    try {
      let reasonBuf = Buffer.from(reason, 'utf8');
      if (reasonBuf.length > MAX_CONTROL_PAYLOAD_BYTES - 2) {
        reasonBuf = reasonBuf.subarray(0, MAX_CONTROL_PAYLOAD_BYTES - 2);
      }
      const payload = Buffer.alloc(2 + reasonBuf.length);
      payload.writeUInt16BE(code, 0);
      reasonBuf.copy(payload, 2);
      this.writeFrame(OPCODE_CLOSE, payload);
      this.socket.end();
      const sock = this.socket;
      setTimeout(() => {
        if (!sock.destroyed) {
          sock.destroy();
        }
      }, 250).unref();
    } catch {
      this.socket.destroy();
    }
    this.onClose(this);
  }

  private terminate(): void {
    if (this.closed) {
      return;
    }
    this.closed = true;
    this.fragmentedOpcode = null;
    this.fragmentedChunks = [];
    this.fragmentedBytes = 0;
    this.buffer = Buffer.alloc(0);
    try {
      this.socket.destroy();
    } catch {
      // ignore
    }
    this.onClose(this);
  }

  private handleSocketClosed(): void {
    if (this.closed) {
      return;
    }
    this.closed = true;
    this.fragmentedOpcode = null;
    this.fragmentedChunks = [];
    this.fragmentedBytes = 0;
    this.buffer = Buffer.alloc(0);
    this.onClose(this);
  }

  private handleData(chunk: Buffer): void {
    if (this.closed) {
      return;
    }
    this.alive = true;
    this.buffer = this.buffer.length === 0 ? chunk : Buffer.concat([this.buffer, chunk]);

    while (!this.closed && this.buffer.length >= 2) {
      const firstByte = this.buffer[0];
      const secondByte = this.buffer[1];
      const fin = (firstByte & 0x80) !== 0;
      const rsv = firstByte & 0x70;
      const opcode = firstByte & 0x0f;
      const masked = (secondByte & 0x80) !== 0;
      let payloadLen = secondByte & 0x7f;

      if (rsv !== 0) {
        this.close(1002, 'Unsupported RSV bits');
        return;
      }
      // RFC 6455 §5.1: client-to-server frames MUST be masked.
      if (!masked) {
        this.close(1002, 'Client frames must be masked');
        return;
      }

      const isControl = (opcode & 0x08) !== 0;
      // RFC 6455 §5.5: control frames MUST NOT be fragmented and MUST have payload <= 125 bytes.
      if (isControl && (!fin || payloadLen > MAX_CONTROL_PAYLOAD_BYTES)) {
        this.close(1002, 'Invalid control frame');
        return;
      }

      let offset = 2;
      if (payloadLen === 126) {
        if (this.buffer.length < offset + 2) {
          return;
        }
        payloadLen = this.buffer.readUInt16BE(offset);
        offset += 2;
      } else if (payloadLen === 127) {
        if (this.buffer.length < offset + 8) {
          return;
        }
        const high = this.buffer.readUInt32BE(offset);
        const low = this.buffer.readUInt32BE(offset + 4);
        if (high > 0 || low > MAX_FRAME_PAYLOAD_BYTES) {
          this.close(1009, 'Payload too large');
          return;
        }
        payloadLen = low;
        offset += 8;
      }

      if (payloadLen > MAX_FRAME_PAYLOAD_BYTES) {
        this.close(1009, 'Payload too large');
        return;
      }

      const frameSize = offset + 4 + payloadLen;
      if (this.buffer.length < frameSize) {
        return;
      }

      const maskKey = this.buffer.subarray(offset, offset + 4);
      const maskedPayload = this.buffer.subarray(offset + 4, frameSize);
      const payload = Buffer.allocUnsafe(payloadLen);
      for (let i = 0; i < payloadLen; i += 1) {
        payload[i] = maskedPayload[i] ^ maskKey[i & 3];
      }

      this.buffer = this.buffer.subarray(frameSize);
      this.processFrame(fin, opcode, payload);
    }
  }

  private processFrame(fin: boolean, opcode: number, payload: Buffer): void {
    if (opcode === OPCODE_CLOSE) {
      this.close(1000, 'Normal closure');
      return;
    }
    if (opcode === OPCODE_PING) {
      this.writeFrame(OPCODE_PONG, payload);
      return;
    }
    if (opcode === OPCODE_PONG) {
      this.alive = true;
      return;
    }

    if (opcode === OPCODE_TEXT) {
      if (this.fragmentedOpcode !== null) {
        this.close(1002, 'Unexpected text frame during fragmentation');
        return;
      }
      if (fin) {
        this.onTextMessage(this, payload.toString('utf8'));
      } else {
        this.fragmentedOpcode = OPCODE_TEXT;
        this.fragmentedChunks = [payload];
        this.fragmentedBytes = payload.length;
      }
      return;
    }

    if (opcode === OPCODE_CONTINUATION) {
      if (this.fragmentedOpcode !== OPCODE_TEXT) {
        this.close(1002, 'Unexpected continuation frame');
        return;
      }
      this.fragmentedBytes += payload.length;
      if (this.fragmentedBytes > MAX_FRAME_PAYLOAD_BYTES) {
        this.close(1009, 'Fragmented message too large');
        return;
      }
      this.fragmentedChunks.push(payload);
      if (fin) {
        const combined = Buffer.concat(this.fragmentedChunks).toString('utf8');
        this.fragmentedOpcode = null;
        this.fragmentedChunks = [];
        this.fragmentedBytes = 0;
        this.onTextMessage(this, combined);
      }
      return;
    }

    this.close(1003, 'Unsupported opcode');
  }

  private writeFrame(opcode: number, payload: Buffer): void {
    if (this.socket.destroyed) {
      return;
    }
    // Backpressure safety cap: prevent slow/stuck clients from causing unbounded RAM growth.
    if (opcode !== OPCODE_CLOSE && this.socket.writableLength > MAX_SOCKET_BACKPRESSURE_BYTES) {
      this.terminate();
      return;
    }
    const len = payload.length;
    let header: Buffer;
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
      header.writeUInt32BE(0, 2);
      header.writeUInt32BE(len, 6);
    }
    try {
      this.socket.write(Buffer.concat([header, payload]));
    } catch {
      this.terminate();
    }
  }
}

export class KernelWebSocketHub {
  private readonly clients = new Set<Rfc6455Client>();
  private readonly tokenManager: TokenManager;
  private readonly logger: DiagnosticsLogger;
  private readonly onClientReady?: (client: WsClientConnection) => void;
  private readonly getAllowedOrigins?: () => ReadonlySet<string>;
  private readonly heartbeatTimer: NodeJS.Timeout | null;
  private eventSeq = 0;

  constructor(
    tokenManager: TokenManager,
    logger: DiagnosticsLogger,
    onClientReady?: (client: WsClientConnection) => void,
    getAllowedOrigins?: () => ReadonlySet<string>,
    heartbeatIntervalMs = DEFAULT_HEARTBEAT_INTERVAL_MS
  ) {
    this.tokenManager = tokenManager;
    this.logger = logger;
    this.onClientReady = onClientReady;
    this.getAllowedOrigins = getAllowedOrigins;
    if (heartbeatIntervalMs > 0) {
      this.heartbeatTimer = setInterval(() => {
        for (const client of Array.from(this.clients)) {
          client.checkHeartbeat();
        }
      }, heartbeatIntervalMs);
      this.heartbeatTimer.unref();
    } else {
      this.heartbeatTimer = null;
    }
  }

  public get clientCount(): number {
    return this.clients.size;
  }

  public createEnvelope<TPayload>(
    type: KernelEventType,
    payload: TPayload,
    sessionId?: string
  ): KernelEventEnvelope<TPayload> {
    this.eventSeq += 1;
    return {
      id: `evt_${Date.now()}_${this.eventSeq}`,
      seq: this.eventSeq,
      type,
      timestamp: Date.now(),
      ...(sessionId ? { sessionId } : {}),
      payload,
    };
  }

  public broadcast<TPayload>(type: KernelEventType, payload: TPayload, sessionId?: string): void {
    const envelope = this.createEnvelope(type, payload, sessionId);
    for (const client of Array.from(this.clients)) {
      try {
        client.sendEnvelope(envelope);
      } catch (err) {
        this.logger.warn('ws', 'Failed to broadcast to WebSocket client', {
          clientId: client.id,
          error: err instanceof Error ? err.message : String(err),
        });
      }
    }
  }

  public handleUpgrade(req: http.IncomingMessage, socket: net.Socket, head: Buffer): void {
    const urlPath = (req.url ?? '/').split('?')[0];
    if (urlPath !== '/ws') {
      this.rejectUpgrade(socket, 404, 'Not Found', {
        error: 'NOT_FOUND',
        message: 'WebSocket endpoint is /ws',
      });
      return;
    }

    // Strict auth verification BEFORE protocol upgrade:
    // - Bearer token: trusted native host client (no Origin required).
    // - Stage Session Cookie: browser/WebView client -> MUST also match exact kernel Origin (prevents CSWSH & cross-port loopback hijacking).
    const hasBearer = this.tokenManager.verifyRequestBearer(req);
    const hasCookie = !hasBearer && this.tokenManager.verifyStageCookie(req);
    if (!hasBearer && !hasCookie) {
      this.logger.warn('ws', 'Rejected unauthorized WebSocket handshake', { path: urlPath });
      this.rejectUpgrade(socket, 401, 'Unauthorized', {
        error: 'UNAUTHORIZED',
        message: 'Missing or invalid auth token',
      });
      return;
    }

    if (hasCookie && !this.isAllowedOrigin(req.headers.origin)) {
      this.logger.warn('ws', 'Rejected WebSocket handshake from disallowed Origin', {
        path: urlPath,
        origin: typeof req.headers.origin === 'string' ? req.headers.origin : '<missing>',
      });
      this.rejectUpgrade(socket, 403, 'Forbidden', {
        error: 'FORBIDDEN_ORIGIN',
        message: 'WebSocket origin is not allowed for stage session cookie auth',
      });
      return;
    }

    const upgradeHeader = (req.headers.upgrade ?? '').toLowerCase();
    const wsKey = req.headers['sec-websocket-key'];
    const wsVersion = req.headers['sec-websocket-version'];
    if (upgradeHeader !== 'websocket' || typeof wsKey !== 'string' || wsVersion !== '13') {
      this.rejectUpgrade(socket, 400, 'Bad Request', {
        error: 'BAD_REQUEST',
        message: 'Invalid WebSocket upgrade headers',
      });
      return;
    }

    const acceptKey = crypto
      .createHash('sha1')
      .update(wsKey + WS_MAGIC_GUID)
      .digest('base64');

    const responseHeaders = [
      'HTTP/1.1 101 Switching Protocols',
      'Upgrade: websocket',
      'Connection: Upgrade',
      `Sec-WebSocket-Accept: ${acceptKey}`,
      '',
      '',
    ].join('\r\n');

    socket.write(responseHeaders);

    const clientId = `ws_${crypto.randomBytes(6).toString('hex')}`;
    const client = new Rfc6455Client(
      clientId,
      socket,
      (sender, text) => this.handleClientMessage(sender, text),
      (closedClient) => {
        this.clients.delete(closedClient as Rfc6455Client);
        this.logger.debug('ws', 'WebSocket client disconnected', { clientId: closedClient.id });
      }
    );

    if (client.isClosed()) {
      return;
    }

    // Register client and emit kernel.ready BEFORE processing any buffered initialHead frames,
    // preventing leaked closed clients and ensuring kernel.ready is always the first server event.
    this.clients.add(client);
    this.logger.info('ws', 'WebSocket client connected', {
      clientId,
      activeClients: this.clients.size,
    });

    this.onClientReady?.(client);
    client.consumeInitialHead(head);
  }

  public closeAll(): void {
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
    }
    for (const client of Array.from(this.clients)) {
      client.close(1001, 'Server shutting down');
    }
    this.clients.clear();
  }

  private isAllowedOrigin(rawOrigin: string | string[] | undefined): boolean {
    const origin = Array.isArray(rawOrigin) ? rawOrigin[0] : rawOrigin;
    if (!origin || origin === 'null') {
      return false;
    }
    let normalized: string;
    try {
      normalized = new URL(origin).origin.toLowerCase();
    } catch {
      return false;
    }
    const allowed = this.getAllowedOrigins?.();
    if (!allowed || allowed.size === 0) {
      return false;
    }
    return allowed.has(normalized);
  }

  private handleClientMessage(client: WsClientConnection, text: string): void {
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      client.sendEnvelope(
        this.createEnvelope('error', {
          code: 'INVALID_JSON',
          message: 'WebSocket message must be valid JSON',
        })
      );
      return;
    }

    if (!parsed || typeof parsed !== 'object') {
      client.sendEnvelope(
        this.createEnvelope('error', {
          code: 'INVALID_ENVELOPE',
          message: 'WebSocket payload must be a JSON object',
        })
      );
      return;
    }

    const msg = parsed as Partial<KernelEventEnvelope>;
    if (msg.type === 'ping') {
      client.sendEnvelope(
        this.createEnvelope(
          'pong',
          {
            replyTo: msg.id ?? null,
            serverTime: Date.now(),
          },
          typeof msg.sessionId === 'string' ? msg.sessionId : undefined
        )
      );
      return;
    }

    client.sendEnvelope(
      this.createEnvelope(
        'error',
        {
          code: 'UNSUPPORTED_EVENT',
          message: `Unsupported event type in Stage 0: ${String(msg.type ?? 'unknown')}`,
        },
        typeof msg.sessionId === 'string' ? msg.sessionId : undefined
      )
    );
  }

  private rejectUpgrade(
    socket: net.Socket,
    statusCode: number,
    statusText: string,
    body: Record<string, unknown>
  ): void {
    const json = JSON.stringify(body);
    const response = [
      `HTTP/1.1 ${statusCode} ${statusText}`,
      'Content-Type: application/json; charset=utf-8',
      `Content-Length: ${Buffer.byteLength(json, 'utf8')}`,
      'Connection: close',
      '',
      json,
    ].join('\r\n');
    socket.write(response);
    socket.end();
  }
}
