import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import { describe, it } from 'node:test';
import { LogSanitizer } from '../src/diagnostics/sanitizer.ts';
import { Stage0PluginHostStub } from '../src/plugin-host/index.ts';
import { TokenManager } from '../src/server/auth.ts';
import { connectRawWebSocket, startTestKernel } from './helpers.ts';

function buildMaskedWsFrame(fin: boolean, opcode: number, payload: Buffer): Buffer {
  const mask = crypto.randomBytes(4);
  const masked = Buffer.allocUnsafe(payload.length);
  for (let i = 0; i < payload.length; i += 1) {
    masked[i] = payload[i] ^ mask[i & 3];
  }
  const first = (fin ? 0x80 : 0x00) | (opcode & 0x0f);
  let header: Buffer;
  if (payload.length < 126) {
    header = Buffer.from([first, 0x80 | payload.length]);
  } else if (payload.length < 65536) {
    header = Buffer.alloc(4);
    header[0] = first;
    header[1] = 0x80 | 126;
    header.writeUInt16BE(payload.length, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = first;
    header[1] = 0x80 | 127;
    header.writeUInt32BE(0, 2);
    header.writeUInt32BE(payload.length, 6);
  }
  return Buffer.concat([header, mask, masked]);
}

describe('Stage 0 Hardening Regressions (P0/P1)', () => {
  it('[P0-6] malformed HTTP request target returns 400 without crashing the kernel', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    try {
      const rawResponse = await new Promise<string>((resolve, reject) => {
        const socket = net.createConnection({ host: ctx.info.host, port: ctx.info.port });
        let data = '';
        socket.on('connect', () => {
          socket.write('GET http://[::1 HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n');
        });
        socket.on('data', (chunk) => {
          data += chunk.toString('utf8');
        });
        socket.on('end', () => resolve(data));
        socket.on('error', reject);
      });

      assert.match(rawResponse, /^HTTP\/1\.1 400 /);

      // Kernel must remain healthy after malformed request
      const healthRes = await fetch(`${ctx.info.baseUrl}/api/v1/health`, {
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      assert.equal(healthRes.status, 200);
    } finally {
      await ctx.cleanup();
    }
  });

  it('[P0-7] blocks symlink escape via directory index.html under /stage/*', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    try {
      const secretFile = path.join(ctx.kernel.partitions.paths.data, 'secret-note.txt');
      fs.writeFileSync(secretFile, 'TOP_SECRET_DATA', 'utf8');

      const subDir = path.join(ctx.kernel.partitions.paths.shell, 'leakdir');
      fs.mkdirSync(subDir, { recursive: true });
      fs.symlinkSync(secretFile, path.join(subDir, 'index.html'));

      const res = await fetch(`${ctx.info.baseUrl}/stage/leakdir`, {
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      assert.equal(res.status, 403);
      const body = await res.text();
      assert.equal(body.includes('TOP_SECRET_DATA'), false);
    } finally {
      await ctx.cleanup();
    }
  });

  it('[P0-1] enforces strict Origin check on Cookie-authenticated WS & HTTP requests', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    try {
      const sessionRes = await fetch(`${ctx.info.baseUrl}/api/v1/stage/session`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      const setCookie = sessionRes.headers.get('set-cookie') ?? '';
      const cookiePair = setCookie.split(';')[0];

      // Mismatched port on 127.0.0.1 (same-site in Chromium, different origin) MUST be rejected
      const crossPortWs = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws', {
        Cookie: cookiePair,
        Origin: 'http://127.0.0.1:3000',
      });
      assert.equal(crossPortWs.upgraded, false);
      if (!crossPortWs.upgraded) {
        assert.equal(crossPortWs.statusCode, 403);
      }

      // Missing Origin on Cookie-authenticated WS MUST be rejected
      const missingOriginWs = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws', {
        Cookie: cookiePair,
      });
      assert.equal(missingOriginWs.upgraded, false);
      if (!missingOriginWs.upgraded) {
        assert.equal(missingOriginWs.statusCode, 403);
      }

      // Matching exact kernel Origin MUST succeed
      const validOriginWs = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws', {
        Cookie: cookiePair,
        Origin: ctx.info.baseUrl,
      });
      assert.equal(validOriginWs.upgraded, true);
      if (validOriginWs.upgraded) {
        const ready = await validOriginWs.nextMessage();
        assert.equal(ready.type, 'kernel.ready');
        assert.equal(typeof ready.seq, 'number');
        validOriginWs.close();
      }

      // Cross-port Origin or cross-site Sec-Fetch-Site on Cookie HTTP API MUST be 403
      const crossPortHttp = await fetch(`${ctx.info.baseUrl}/api/v1/status`, {
        headers: { Cookie: cookiePair, Origin: 'http://127.0.0.1:3000' },
      });
      assert.equal(crossPortHttp.status, 403);

      const crossSiteHttp = await fetch(`${ctx.info.baseUrl}/api/v1/status`, {
        headers: { Cookie: cookiePair, 'Sec-Fetch-Site': 'cross-site' },
      });
      assert.equal(crossSiteHttp.status, 403);

      // Cross-port loopback GET (e.g. 127.0.0.1:3000 -> 127.0.0.1:18765) sends Sec-Fetch-Site: same-site
      const sameSiteCrossPortHttp = await fetch(`${ctx.info.baseUrl}/api/v1/status`, {
        headers: { Cookie: cookiePair, 'Sec-Fetch-Site': 'same-site' },
      });
      assert.equal(sameSiteCrossPortHttp.status, 403);

      // Genuine main-stage same-origin fetch MUST still succeed
      const sameOriginHttp = await fetch(`${ctx.info.baseUrl}/api/v1/status`, {
        headers: { Cookie: cookiePair, 'Sec-Fetch-Site': 'same-origin' },
      });
      assert.equal(sameOriginHttp.status, 200);
    } finally {
      await ctx.cleanup();
    }
  });

  it('[P1-6] prevents WS zombie client leak on initialHead close and caps fragmented message size', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    try {
      // 1) Send WS upgrade + immediate CLOSE frame in the same TCP write (initialHead)
      const closeFrame = buildMaskedWsFrame(true, 0x8, Buffer.from([0x03, 0xe8]));
      await new Promise<void>((resolve, reject) => {
        const key = crypto.randomBytes(16).toString('base64');
        const socket = net.createConnection({ host: ctx.info.host, port: ctx.info.port });
        socket.on('connect', () => {
          const req = [
            'GET /ws HTTP/1.1',
            `Host: ${ctx.info.host}:${ctx.info.port}`,
            'Upgrade: websocket',
            'Connection: Upgrade',
            `Sec-WebSocket-Key: ${key}`,
            'Sec-WebSocket-Version: 13',
            `Authorization: Bearer ${ctx.token}`,
            '',
            '',
          ].join('\r\n');
          socket.write(Buffer.concat([Buffer.from(req, 'utf8'), closeFrame]));
        });
        socket.resume();
        socket.on('close', () => resolve());
        socket.on('error', () => resolve());
        setTimeout(() => {
          socket.destroy();
          reject(new Error('Timed out waiting for immediate-close socket to terminate'));
        }, 2000).unref();
      });

      assert.equal(ctx.kernel.wsHub.clientCount, 0, 'Closed initialHead client must not leak in wsHub');

      // 2) Send fragmented TEXT frames totaling > 1 MiB -> server MUST close with 1009
      const closeCode = await new Promise<number>((resolve, reject) => {
        const key = crypto.randomBytes(16).toString('base64');
        const socket = net.createConnection({ host: ctx.info.host, port: ctx.info.port });
        let upgraded = false;
        let buf = Buffer.alloc(0);
        socket.on('connect', () => {
          const req = [
            'GET /ws HTTP/1.1',
            `Host: ${ctx.info.host}:${ctx.info.port}`,
            'Upgrade: websocket',
            'Connection: Upgrade',
            `Sec-WebSocket-Key: ${key}`,
            'Sec-WebSocket-Version: 13',
            `Authorization: Bearer ${ctx.token}`,
            '',
            '',
          ].join('\r\n');
          socket.write(req);
        });
        socket.on('data', (chunk) => {
          buf = Buffer.concat([buf, chunk]);
          if (!upgraded) {
            const idx = buf.indexOf('\r\n\r\n');
            if (idx === -1) return;
            upgraded = true;
            buf = buf.subarray(idx + 4);
            const part = Buffer.alloc(600 * 1024, 0x61); // 600 KiB
            socket.write(buildMaskedWsFrame(false, 0x1, part));
            socket.write(buildMaskedWsFrame(true, 0x0, part)); // total 1.2 MiB > 1 MiB cap
          }
          // Parse server frames looking for CLOSE (0x8)
          while (buf.length >= 2) {
            const opcode = buf[0] & 0x0f;
            let len = buf[1] & 0x7f;
            let off = 2;
            if (len === 126) {
              if (buf.length < 4) return;
              len = buf.readUInt16BE(2);
              off = 4;
            } else if (len === 127) {
              if (buf.length < 10) return;
              len = buf.readUInt32BE(6);
              off = 10;
            }
            if (buf.length < off + len) return;
            const payload = buf.subarray(off, off + len);
            buf = buf.subarray(off + len);
            if (opcode === 0x8 && payload.length >= 2) {
              resolve(payload.readUInt16BE(0));
              socket.destroy();
              return;
            }
          }
        });
        socket.on('error', reject);
        setTimeout(() => {
          socket.destroy();
          reject(new Error('Timed out waiting for 1009 close frame'));
        }, 3000).unref();
      });

      assert.equal(closeCode, 1009);
      assert.equal(ctx.kernel.wsHub.clientCount, 0);
    } finally {
      await ctx.cleanup();
    }
  });

  it('[P1-7] shuts down promptly despite idle keep-alive sockets and serves L1 game/font MIME types', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    let keepAliveSocket: net.Socket | null = null;
    try {
      // Serve a .glb asset and verify exact MIME type
      fs.writeFileSync(path.join(ctx.kernel.partitions.paths.shell, 'model.glb'), Buffer.from('glTF'));
      const glbRes = await fetch(`${ctx.info.baseUrl}/stage/model.glb`, {
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      assert.equal(glbRes.status, 200);
      assert.equal(glbRes.headers.get('content-type'), 'model/gltf-binary');

      // Hold an idle HTTP/1.1 keep-alive connection open
      keepAliveSocket = await new Promise<net.Socket>((resolve, reject) => {
        const s = net.createConnection({ host: ctx.info.host, port: ctx.info.port });
        s.on('connect', () => {
          s.write(
            `GET /api/v1/health HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${ctx.token}\r\nConnection: keep-alive\r\n\r\n`
          );
        });
        s.once('data', () => {
          s.resume();
          resolve(s);
        });
        s.on('error', reject);
      });

      const stopBegin = Date.now();
      await ctx.kernel.stop();
      const stopElapsedMs = Date.now() - stopBegin;
      assert.ok(stopElapsedMs < 1200, `Expected prompt stop with keep-alive socket, took ${stopElapsedMs}ms`);
    } finally {
      keepAliveSocket?.destroy();
      fs.rmSync(ctx.rootDir, { recursive: true, force: true });
    }
  });

  it('[P1-8] serializes concurrent Git ops and preserves design-tokens.css & Chinese paths', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    try {
      const authHeaders = {
        Authorization: `Bearer ${ctx.token}`,
        'Content-Type': 'application/json',
      };

      // Write files including `*token*` filename & Chinese filename
      const tokenCss = path.join(ctx.kernel.partitions.paths.shell, 'design-tokens.css');
      const cnPlugin = path.join(ctx.kernel.partitions.paths.plugins, '测试插件.js');
      fs.writeFileSync(tokenCss, ':root { --accent: #38bdf8; }\n', 'utf8');
      fs.writeFileSync(cnPlugin, 'export const ok = true;\n', 'utf8');

      // Verify status deterministically before committing (design-tokens.css not ignored; Chinese filename unescaped)
      const statusBefore = await fetch(`${ctx.info.baseUrl}/api/v1/git/status`, { headers: authHeaders });
      assert.equal(statusBefore.status, 200);
      const statusBeforeJson = (await statusBefore.json()) as { changedFiles: string[]; clean: boolean };
      assert.equal(statusBeforeJson.clean, false);
      assert.ok(
        statusBeforeJson.changedFiles.some((line) => line.includes('design-tokens.css')),
        `Expected design-tokens.css to be tracked, got: ${JSON.stringify(statusBeforeJson.changedFiles)}`
      );
      assert.ok(
        statusBeforeJson.changedFiles.some((line) => line.includes('测试插件.js')),
        `Expected unescaped Chinese filename in porcelain output, got: ${JSON.stringify(statusBeforeJson.changedFiles)}`
      );

      // Concurrent status + duplicate commit + log requests must serialize cleanly without .git/index.lock errors
      const [concurrentStatus, commitRes1, commitRes2, concurrentLog] = await Promise.all([
        fetch(`${ctx.info.baseUrl}/api/v1/git/status`, { headers: authHeaders }),
        fetch(`${ctx.info.baseUrl}/api/v1/git/commit`, {
          method: 'POST',
          headers: authHeaders,
          body: JSON.stringify({ message: 'feat: add design-tokens & chinese plugin' }),
        }),
        fetch(`${ctx.info.baseUrl}/api/v1/git/commit`, {
          method: 'POST',
          headers: authHeaders,
          body: JSON.stringify({ message: 'feat: duplicate concurrent commit attempt' }),
        }),
        fetch(`${ctx.info.baseUrl}/api/v1/git/log?limit=5`, { headers: authHeaders }),
      ]);
      assert.equal(concurrentStatus.status, 200);
      assert.equal(commitRes1.status, 200);
      assert.equal(commitRes2.status, 200);
      assert.equal(concurrentLog.status, 200);

      const commit1Json = (await commitRes1.json()) as { committed: boolean };
      const commit2Json = (await commitRes2.json()) as { committed: boolean };
      assert.equal(
        Number(commit1Json.committed) + Number(commit2Json.committed),
        1,
        `Exactly one concurrent commit should succeed, got: ${JSON.stringify([commit1Json, commit2Json])}`
      );

      // Modify tracked file and check leading-space porcelain format (" M shell/design-tokens.css")
      fs.writeFileSync(tokenCss, ':root { --accent: #ef4444; }\n', 'utf8');
      const dirtyRes = await fetch(`${ctx.info.baseUrl}/api/v1/git/status`, { headers: authHeaders });
      assert.equal(dirtyRes.status, 200);
      const dirtyJson = (await dirtyRes.json()) as { clean: boolean; changedFiles: string[] };
      assert.equal(dirtyJson.clean, false);
      assert.ok(
        dirtyJson.changedFiles.some((line) => line === ' M shell/design-tokens.css'),
        `Expected preserved leading space in porcelain status, got: ${JSON.stringify(dirtyJson.changedFiles)}`
      );
    } finally {
      await ctx.cleanup();
    }
  });

  it('[P1-9] ignores node_modules & temp files in hot-reload while still reloading real plugin changes', async () => {
    const ctx = await startTestKernel({ enableHotReload: true, hotReloadDebounceMs: 40 });
    try {
      const wsClient = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws', {
        Authorization: `Bearer ${ctx.token}`,
      });
      assert.equal(wsClient.upgraded, true);
      if (wsClient.upgraded) {
        try {
          await wsClient.nextMessage(); // kernel.ready

          // Writes under node_modules and editor swap/temp files MUST NOT trigger stage.reload
          const nmDir = path.join(ctx.kernel.partitions.paths.plugins, 'node_modules', 'dummy');
          fs.mkdirSync(nmDir, { recursive: true });
          fs.writeFileSync(path.join(nmDir, 'index.js'), 'module.exports = 1;\n', 'utf8');
          fs.writeFileSync(path.join(ctx.kernel.partitions.paths.plugins, '.draft.swp'), 'tmp\n', 'utf8');
          await assert.rejects(wsClient.nextMessage(200), /Timed out/);

          // Genuine plugin file change afterwards MUST still trigger stage.reload
          fs.writeFileSync(
            path.join(ctx.kernel.partitions.paths.plugins, 'real-plugin.js'),
            'export const active = true;\n',
            'utf8'
          );
          const reloadEvt = await wsClient.nextMessage(3000);
          assert.equal(reloadEvt.type, 'stage.reload');
          assert.equal(reloadEvt.payload.reason, 'file-change');
        } finally {
          wsClient.close();
        }
      }
    } finally {
      await ctx.cleanup();
    }
  });

  it('[P1-4/P2] bounds TokenManager sessions, hardens manifest validation & extended secret redaction', () => {
    const sanitizer = new LogSanitizer();
    const mgr = new TokenManager('0123456789abcdef0123456789abcdef', sanitizer, 60_000, 3);
    for (let i = 0; i < 6; i += 1) {
      mgr.issueStageSessionCookie();
    }
    assert.equal(mgr.activeSessionCount(), 3);

    const host = new Stage0PluginHostStub();
    assert.equal(
      host.validateManifest({
        id: 'ok.plugin',
        name: 'Bad Entry',
        version: '1.0.0',
        slots: ['stage.fullscreen'],
        permissions: [],
        entry: '../../data/secret.js',
      }),
      false
    );
    assert.equal(
      host.validateManifest({
        id: '../escape',
        name: 'Bad ID',
        version: '1.0.0',
        slots: ['stage.fullscreen'],
        permissions: [],
        entry: 'index.html',
      }),
      false
    );

    const redacted = sanitizer.sanitizeString(
      'AKIAIOSFODNN7EXAMPLE eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abc123def456 x-api-key: mysecretvalue'
    );
    assert.equal(redacted.includes('AKIAIOSFODNN7EXAMPLE'), false);
    assert.equal(redacted.includes('eyJhbGciOiJIUzI1NiJ9'), false);
    assert.equal(redacted.includes('mysecretvalue'), false);
    const obj = sanitizer.sanitizeValue({ openaiApiKey: 'raw-key', claudeToken: 'raw-tok' }) as Record<string, string>;
    assert.equal(obj.openaiApiKey, '[REDACTED]');
    assert.equal(obj.claudeToken, '[REDACTED]');
  });

  it('[PRoot-restart] POST /api/v1/shutdown requires Bearer auth and invokes graceful shutdown', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    let shutdownCalled = 0;
    let resolveShutdown!: () => void;
    const shutdownPromise = new Promise<void>((resolve) => {
      resolveShutdown = resolve;
    });
    ctx.kernel.setShutdownHandler(() => {
      shutdownCalled += 1;
      resolveShutdown();
    });
    try {
      // Stage session cookie MUST NOT authorize /api/v1/shutdown
      const sessionRes = await fetch(`${ctx.info.baseUrl}/api/v1/stage/session`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      const cookiePair = (sessionRes.headers.get('set-cookie') ?? '').split(';')[0];
      const cookieShutdown = await fetch(`${ctx.info.baseUrl}/api/v1/shutdown`, {
        method: 'POST',
        headers: { Cookie: cookiePair },
      });
      assert.equal(cookieShutdown.status, 401);
      assert.equal(shutdownCalled, 0);

      // Valid Bearer token returns 200 with PID and triggers shutdown once
      const res = await fetch(`${ctx.info.baseUrl}/api/v1/shutdown`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      assert.equal(res.status, 200);
      const body = (await res.json()) as { ok: boolean; pid: number; shuttingDown: boolean };
      assert.equal(body.ok, true);
      assert.equal(body.pid, process.pid);
      assert.equal(body.shuttingDown, true);

      await shutdownPromise;
      assert.equal(shutdownCalled, 1);
    } finally {
      await ctx.cleanup();
    }
  });
});
