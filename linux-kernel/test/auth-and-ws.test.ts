import assert from 'node:assert/strict';
import fs from 'node:fs';
import { describe, it } from 'node:test';
import { loadConfigFromEnv } from '../src/config.ts';
import { connectRawWebSocket, startTestKernel } from './helpers.ts';

describe('HTTP/WebSocket Auth Token & Protocol (AC-0-05)', () => {
  it('refuses binding non-loopback host unless explicitly allowed', () => {
    assert.throws(
      () => loadConfigFromEnv({ MORPHSTAGE_HOST: '0.0.0.0' }),
      /Refusing to bind non-loopback host/
    );
  });

  it('rejects missing and wrong Bearer tokens with HTTP 401 across all protected routes', async () => {
    const ctx = await startTestKernel();
    try {
      const routes: Array<[string, string]> = [
        ['GET', '/api/v1/health'],
        ['GET', '/api/v1/status'],
        ['GET', '/api/v1/git/status'],
        ['GET', '/api/v1/git/log'],
        ['POST', '/api/v1/git/commit'],
        ['POST', '/api/v1/git/rollback'],
        ['GET', '/api/v1/diagnostics'],
        ['POST', '/api/v1/stage/session'],
        ['POST', '/api/v1/shutdown'],
        ['GET', '/stage/'],
      ];

      for (const [method, route] of routes) {
        const resNoAuth = await fetch(`${ctx.info.baseUrl}${route}`, { method });
        assert.equal(resNoAuth.status, 401, `${method} ${route} without token must be 401`);
        const bodyNoAuth = (await resNoAuth.json()) as { error: string };
        assert.equal(bodyNoAuth.error, 'UNAUTHORIZED');

        const resWrongAuth = await fetch(`${ctx.info.baseUrl}${route}`, {
          method,
          headers: { Authorization: 'Bearer wrong-token-value-1234567890' },
        });
        assert.equal(resWrongAuth.status, 401, `${method} ${route} with wrong token must be 401`);
      }
    } finally {
      await ctx.cleanup();
    }
  });

  it('accepts valid Bearer token on HTTP endpoints and mints HttpOnly stage cookie', async () => {
    const ctx = await startTestKernel();
    try {
      const authHeaders = { Authorization: `Bearer ${ctx.token}` };

      const healthRes = await fetch(`${ctx.info.baseUrl}/api/v1/health`, { headers: authHeaders });
      assert.equal(healthRes.status, 200);
      const health = (await healthRes.json()) as { ok: boolean; status: string; version: string };
      assert.equal(health.ok, true);
      assert.equal(health.status, 'ready');
      assert.equal(health.version, '0.1.0-stage0');

      const statusRes = await fetch(`${ctx.info.baseUrl}/api/v1/status`, { headers: authHeaders });
      assert.equal(statusRes.status, 200);
      const status = (await statusRes.json()) as {
        status: string;
        stages: { pluginHost: string; agentBackends: string; mcpHub: string };
      };
      assert.equal(status.status, 'ready');
      assert.equal(status.stages.pluginHost, 'stub-stage0');
      assert.equal(status.stages.agentBackends, 'stub-stage0');
      assert.equal(status.stages.mcpHub, 'stub-stage0');

      // Mint HttpOnly SameSite=Strict stage session cookie
      const sessionRes = await fetch(`${ctx.info.baseUrl}/api/v1/stage/session`, {
        method: 'POST',
        headers: authHeaders,
      });
      assert.equal(sessionRes.status, 200);
      const setCookie = sessionRes.headers.get('set-cookie') ?? '';
      assert.match(setCookie, /morphstage_stage_session=[a-f0-9]+/i);
      assert.match(setCookie, /HttpOnly/i);
      assert.match(setCookie, /SameSite=Strict/i);
      const cookiePair = setCookie.split(';')[0];

      // Cookie authorizes /stage/ and read-only /api/v1/status, but NOT mutating /api/v1/git/rollback
      const stageWithCookie = await fetch(`${ctx.info.baseUrl}/stage/`, {
        headers: { Cookie: cookiePair },
      });
      assert.equal(stageWithCookie.status, 200);

      const rollbackWithCookieOnly = await fetch(`${ctx.info.baseUrl}/api/v1/git/rollback`, {
        method: 'POST',
        headers: { Cookie: cookiePair },
      });
      assert.equal(rollbackWithCookieOnly.status, 401);
    } finally {
      await ctx.cleanup();
    }
  });

  it('rejects unauthorized WebSocket handshakes with 401 and exchanges ping/pong when authorized', async () => {
    const ctx = await startTestKernel();
    try {
      const noToken = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws');
      assert.equal(noToken.upgraded, false);
      if (!noToken.upgraded) {
        assert.equal(noToken.statusCode, 401);
      }

      const wrongToken = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws', {
        Authorization: 'Bearer invalid-token-abcdef',
      });
      assert.equal(wrongToken.upgraded, false);
      if (!wrongToken.upgraded) {
        assert.equal(wrongToken.statusCode, 401);
      }

      const client = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws', {
        Authorization: `Bearer ${ctx.token}`,
      });
      assert.equal(client.upgraded, true);
      if (client.upgraded) {
        try {
          const ready = await client.nextMessage();
          assert.equal(ready.type, 'kernel.ready');
          assert.equal(ready.payload.version, '0.1.0-stage0');

          client.sendJson({
            id: 'ping_1',
            type: 'ping',
            timestamp: Date.now(),
            sessionId: 'sess_stage0',
            payload: {},
          });
          const pong = await client.nextMessage();
          assert.equal(pong.type, 'pong');
          assert.equal(pong.sessionId, 'sess_stage0');
          assert.equal(pong.payload.replyTo, 'ping_1');
        } finally {
          client.close();
        }
      }

      // Verify auth token NEVER leaked into diagnostics snapshot or disk logs
      const diagRes = await fetch(`${ctx.info.baseUrl}/api/v1/diagnostics`, {
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      const diagText = await diagRes.text();
      assert.equal(diagText.includes(ctx.token), false, 'Auth token must never appear in diagnostics');

      const logFile = ctx.kernel.logger.getLogFilePath();
      const diskLogs = fs.readFileSync(logFile, 'utf8');
      assert.equal(diskLogs.includes(ctx.token), false, 'Auth token must never appear in log files');
    } finally {
      await ctx.cleanup();
    }
  });
});
