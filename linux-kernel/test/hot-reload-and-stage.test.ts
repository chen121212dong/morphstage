import assert from 'node:assert/strict';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { describe, it } from 'node:test';
import { Stage0PluginHostStub } from '../src/plugin-host/index.ts';
import { connectRawWebSocket, startTestKernel } from './helpers.ts';

describe('Main Stage Serving & WebSocket Hot Reload (AC-0-06)', () => {
  it('serves built-in default stage by default and validates manifest contract', async () => {
    const ctx = await startTestKernel();
    try {
      const manifestRaw = fs.readFileSync(
        path.join(ctx.kernel.config.builtinStageDir, 'manifest.json'),
        'utf8'
      );
      const pluginHost = new Stage0PluginHostStub();
      assert.equal(pluginHost.validateManifest(JSON.parse(manifestRaw)), true);

      const res = await fetch(`${ctx.info.baseUrl}/stage/`, {
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      assert.equal(res.status, 200);
      assert.equal(res.headers.get('x-morphstage-asset-source'), 'builtin-default-stage');
      const html = await res.text();
      assert.match(html, /MorphStage 主舞台/);
    } finally {
      await ctx.cleanup();
    }
  });

  it('overrides default stage from /workspace/shell and broadcasts stage.reload on file change', async () => {
    const ctx = await startTestKernel({ hotReloadDebounceMs: 40 });
    try {
      const wsClient = await connectRawWebSocket(ctx.info.host, ctx.info.port, '/ws', {
        Authorization: `Bearer ${ctx.token}`,
      });
      assert.equal(wsClient.upgraded, true);
      if (!wsClient.upgraded) return;

      try {
        const ready = await wsClient.nextMessage();
        assert.equal(ready.type, 'kernel.ready');

        const shellIndexPath = path.join(ctx.kernel.partitions.paths.shell, 'index.html');
        fs.writeFileSync(shellIndexPath, '<html><body><h1>Hot Reload v2</h1></body></html>', 'utf8');

        const reloadEvt = await wsClient.nextMessage(3000);
        assert.equal(reloadEvt.type, 'stage.reload');
        assert.equal(reloadEvt.payload.reason, 'file-change');
        assert.equal(reloadEvt.payload.reloadCount, 1);

        const stageRes = await fetch(`${ctx.info.baseUrl}/stage/`, {
          headers: { Authorization: `Bearer ${ctx.token}` },
        });
        assert.equal(stageRes.status, 200);
        assert.equal(stageRes.headers.get('x-morphstage-asset-source'), 'workspace-shell');
        const html = await stageRes.text();
        assert.match(html, /Hot Reload v2/);
      } finally {
        wsClient.close();
      }
    } finally {
      await ctx.cleanup();
    }
  });

  it('blocks path traversal attempts on /stage/*', async () => {
    const ctx = await startTestKernel();
    try {
      const statusCode = await new Promise<number>((resolve, reject) => {
        const req = http.request(
          {
            host: ctx.info.host,
            port: ctx.info.port,
            path: '/stage/%2e%2e/%2e%2e/data/secret.txt',
            method: 'GET',
            headers: { Authorization: `Bearer ${ctx.token}` },
          },
          (res) => {
            res.resume();
            resolve(res.statusCode ?? 0);
          }
        );
        req.on('error', reject);
        req.end();
      });
      assert.equal(statusCode, 403);
    } finally {
      await ctx.cleanup();
    }
  });
});
