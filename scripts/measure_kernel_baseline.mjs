#!/usr/bin/env node
/**
 * MorphStage Stage 0 (WBS 0.11 / AC-0-12) Host Kernel Baseline Measurement Script.
 * Measures actual Node.js microkernel startup, authenticated HTTP health latency,
 * WebSocket handshake latency, and file-change -> stage.reload broadcast latency
 * without fabricating device metrics.
 */

import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { performance } from 'node:perf_hooks';
import { fileURLToPath } from 'node:url';
import { generateAuthToken, resolveDefaultBuiltinStageDir, resolvePartitions } from '../linux-kernel/src/config.ts';
import { MorphStageKernelServer } from '../linux-kernel/src/server/http-server.ts';
import { connectRawWebSocket } from '../linux-kernel/test/helpers.ts';

const ITERATIONS = Number.parseInt(process.env.BASELINE_RUNS ?? '5', 10) || 5;

function stats(values) {
  const sorted = [...values].sort((a, b) => a - b);
  const sum = sorted.reduce((acc, v) => acc + v, 0);
  const mid = Math.floor(sorted.length / 2);
  const median = sorted.length % 2 === 0 ? (sorted[mid - 1] + sorted[mid]) / 2 : sorted[mid];
  return {
    minMs: Number(sorted[0].toFixed(2)),
    medianMs: Number(median.toFixed(2)),
    avgMs: Number((sum / sorted.length).toFixed(2)),
    maxMs: Number(sorted[sorted.length - 1].toFixed(2)),
  };
}

async function runSingleIteration() {
  const rootDir = fs.mkdtempSync(path.join(os.tmpdir(), 'morphstage-baseline-'));
  const token = generateAuthToken();
  const config = {
    host: '127.0.0.1',
    port: 0,
    authToken: token,
    partitions: resolvePartitions(rootDir, {}),
    builtinStageDir: resolveDefaultBuiltinStageDir(),
    enableHotReload: true,
    hotReloadDebounceMs: 50,
    allowRemoteBind: false,
  };

  const t0 = performance.now();
  const kernel = new MorphStageKernelServer(config);
  const info = await kernel.start();
  const kernelReadyMs = performance.now() - t0;

  try {
    const tHealth0 = performance.now();
    const healthRes = await fetch(`${info.baseUrl}/api/v1/health`, {
      headers: { Authorization: `Bearer ${token}` },
    });
    if (!healthRes.ok) {
      throw new Error(`Health check failed: ${healthRes.status}`);
    }
    await healthRes.json();
    const httpHealthMs = performance.now() - tHealth0;

    const tWs0 = performance.now();
    const wsClient = await connectRawWebSocket(info.host, info.port, '/ws', {
      Authorization: `Bearer ${token}`,
    });
    if (!wsClient.upgraded) {
      throw new Error(`WS handshake failed: ${wsClient.statusCode}`);
    }
    await wsClient.nextMessage(2000); // kernel.ready
    const wsHandshakeMs = performance.now() - tWs0;

    const tReload0 = performance.now();
    fs.writeFileSync(
      path.join(kernel.partitions.paths.shell, 'index.html'),
      `<html><body>baseline ${Date.now()}</body></html>`,
      'utf8'
    );
    const reloadEvt = await wsClient.nextMessage(3000);
    if (reloadEvt.type !== 'stage.reload') {
      throw new Error(`Unexpected WS event: ${reloadEvt.type}`);
    }
    const hotReloadBroadcastMs = performance.now() - tReload0;

    wsClient.close();
    return {
      kernelReadyMs,
      httpHealthMs,
      wsHandshakeMs,
      hotReloadBroadcastMs,
    };
  } finally {
    await kernel.stop();
    fs.rmSync(rootDir, { recursive: true, force: true });
  }
}

async function main() {
  const results = [];
  for (let i = 0; i < ITERATIONS; i += 1) {
    results.push(await runSingleIteration());
  }

  const report = {
    measuredAt: new Date().toISOString(),
    environment: {
      platform: process.platform,
      arch: process.arch,
      nodeVersion: process.version,
      osRelease: os.release(),
      cpuModel: os.cpus()[0]?.model ?? 'unknown',
      cpuCount: os.cpus().length,
      scope: 'host-linux-arm64 (non-PRoot; vivo OriginOS PRoot device baseline pending real device run)',
    },
    iterations: ITERATIONS,
    hotReloadDebounceMs: 50,
    metrics: {
      kernelReadyMs: stats(results.map((r) => r.kernelReadyMs)),
      httpHealthMs: stats(results.map((r) => r.httpHealthMs)),
      wsHandshakeMs: stats(results.map((r) => r.wsHandshakeMs)),
      hotReloadBroadcastMs: stats(results.map((r) => r.hotReloadBroadcastMs)),
    },
  };

  console.log(JSON.stringify(report, null, 2));
}

void main().catch((err) => {
  console.error(err);
  process.exit(1);
});
