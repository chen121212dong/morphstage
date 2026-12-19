import crypto from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { generateAuthToken, resolveDefaultBuiltinStageDir, resolvePartitions } from '../src/config.ts';
import type { KernelConfig } from '../src/config.ts';
import { MorphStageKernelServer } from '../src/server/http-server.ts';
import type { StartedKernelInfo } from '../src/server/http-server.ts';
import type { KernelEventEnvelope } from '../src/protocol/types.ts';

export interface TestKernelContext {
  rootDir: string;
  token: string;
  kernel: MorphStageKernelServer;
  info: StartedKernelInfo;
  cleanup: () => Promise<void>;
}

export async function startTestKernel(
  overrides: Partial<KernelConfig> = {}
): Promise<TestKernelContext> {
  const rootDir = fs.mkdtempSync(path.join(os.tmpdir(), 'morphstage-kernel-test-'));
  const token = overrides.authToken ?? generateAuthToken();
  const config: KernelConfig = {
    host: '127.0.0.1',
    port: 0,
    authToken: token,
    partitions: resolvePartitions(rootDir, {}),
    builtinStageDir: resolveDefaultBuiltinStageDir(),
    enableHotReload: true,
    hotReloadDebounceMs: 60,
    allowRemoteBind: false,
    ...overrides,
  };

  const kernel = new MorphStageKernelServer(config);
  const info = await kernel.start();

  return {
    rootDir,
    token,
    kernel,
    info,
    cleanup: async () => {
      await kernel.stop();
      fs.rmSync(rootDir, { recursive: true, force: true });
    },
  };
}

export interface WsHandshakeFailure {
  upgraded: false;
  statusCode: number;
  rawHeader: string;
  body: string;
}

export interface TestWsClient {
  upgraded: true;
  sendJson(data: unknown): void;
  nextMessage(timeoutMs?: number): Promise<KernelEventEnvelope>;
  close(): void;
}

export async function connectRawWebSocket(
  host: string,
  port: number,
  wsPath: string,
  headers: Record<string, string> = {}
): Promise<TestWsClient | WsHandshakeFailure> {
  const key = crypto.randomBytes(16).toString('base64');

  return await new Promise((resolve, reject) => {
    const socket = net.createConnection({ host, port });
    let handshakeDone = false;
    let headerBuf = Buffer.alloc(0);
    let frameBuf = Buffer.alloc(0);
    const queuedMessages: KernelEventEnvelope[] = [];
    const waiters: Array<{
      resolve: (msg: KernelEventEnvelope) => void;
      reject: (err: Error) => void;
      timer: NodeJS.Timeout;
    }> = [];

    const pushMessage = (msg: KernelEventEnvelope) => {
      const waiter = waiters.shift();
      if (waiter) {
        clearTimeout(waiter.timer);
        waiter.resolve(msg);
      } else {
        queuedMessages.push(msg);
      }
    };

    const parseServerFrames = () => {
      while (frameBuf.length >= 2) {
        const opcode = frameBuf[0] & 0x0f;
        let len = frameBuf[1] & 0x7f;
        let offset = 2;
        if (len === 126) {
          if (frameBuf.length < 4) return;
          len = frameBuf.readUInt16BE(2);
          offset = 4;
        } else if (len === 127) {
          if (frameBuf.length < 10) return;
          len = frameBuf.readUInt32BE(6);
          offset = 10;
        }
        if (frameBuf.length < offset + len) return;
        const payload = frameBuf.subarray(offset, offset + len);
        frameBuf = frameBuf.subarray(offset + len);
        if (opcode === 0x1) {
          pushMessage(JSON.parse(payload.toString('utf8')) as KernelEventEnvelope);
        }
      }
    };

    socket.on('error', (err) => {
      if (!handshakeDone) {
        reject(err);
      }
    });

    socket.on('connect', () => {
      const lines = [
        `GET ${wsPath} HTTP/1.1`,
        `Host: ${host}:${port}`,
        'Upgrade: websocket',
        'Connection: Upgrade',
        `Sec-WebSocket-Key: ${key}`,
        'Sec-WebSocket-Version: 13',
        ...Object.entries(headers).map(([k, v]) => `${k}: ${v}`),
        '',
        '',
      ];
      socket.write(lines.join('\r\n'));
    });

    socket.on('data', (chunk: Buffer) => {
      if (!handshakeDone) {
        headerBuf = Buffer.concat([headerBuf, chunk]);
        const sepIdx = headerBuf.indexOf('\r\n\r\n');
        if (sepIdx === -1) return;

        handshakeDone = true;
        const rawHeader = headerBuf.subarray(0, sepIdx).toString('utf8');
        const remainder = headerBuf.subarray(sepIdx + 4);
        const statusMatch = /^HTTP\/1\.1\s+(\d+)/.exec(rawHeader);
        const statusCode = statusMatch ? Number.parseInt(statusMatch[1], 10) : 0;

        if (statusCode !== 101) {
          let bodyBuf = remainder;
          const finishFailure = () => {
            resolve({
              upgraded: false,
              statusCode,
              rawHeader,
              body: bodyBuf.toString('utf8'),
            });
          };
          socket.on('data', (more: Buffer) => {
            bodyBuf = Buffer.concat([bodyBuf, more]);
          });
          socket.once('end', finishFailure);
          socket.once('close', finishFailure);
          return;
        }

        frameBuf = remainder;
        parseServerFrames();

        const client: TestWsClient = {
          upgraded: true,
          sendJson(data: unknown) {
            const payload = Buffer.from(JSON.stringify(data), 'utf8');
            const mask = crypto.randomBytes(4);
            const masked = Buffer.allocUnsafe(payload.length);
            for (let i = 0; i < payload.length; i += 1) {
              masked[i] = payload[i] ^ mask[i & 3];
            }
            let header: Buffer;
            if (payload.length < 126) {
              header = Buffer.from([0x81, 0x80 | payload.length]);
            } else {
              header = Buffer.alloc(4);
              header[0] = 0x81;
              header[1] = 0x80 | 126;
              header.writeUInt16BE(payload.length, 2);
            }
            socket.write(Buffer.concat([header, mask, masked]));
          },
          nextMessage(timeoutMs = 3000): Promise<KernelEventEnvelope> {
            const existing = queuedMessages.shift();
            if (existing) {
              return Promise.resolve(existing);
            }
            return new Promise((resMsg, rejMsg) => {
              const waiter = {
                resolve: resMsg,
                reject: rejMsg,
                timer: null as unknown as NodeJS.Timeout,
              };
              waiter.timer = setTimeout(() => {
                const idx = waiters.indexOf(waiter);
                if (idx !== -1) {
                  waiters.splice(idx, 1);
                }
                rejMsg(new Error(`Timed out waiting for WebSocket message after ${timeoutMs}ms`));
              }, timeoutMs);
              waiter.timer.unref();
              waiters.push(waiter);
            });
          },
          close() {
            for (const waiter of waiters.splice(0, waiters.length)) {
              clearTimeout(waiter.timer);
            }
            socket.destroy();
          },
        };
        resolve(client);
      } else {
        frameBuf = Buffer.concat([frameBuf, chunk]);
        parseServerFrames();
      }
    });
  });
}
