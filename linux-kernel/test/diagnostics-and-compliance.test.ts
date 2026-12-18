import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';
import { DiagnosticsLogger } from '../src/diagnostics/logger.ts';
import { LogSanitizer } from '../src/diagnostics/sanitizer.ts';
import { Stage0McpHubStub } from '../src/mcp-hub/index.ts';
import { Stage0PluginHostStub } from '../src/plugin-host/index.ts';

function listFilesRecursive(dir: string): string[] {
  const results: string[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...listFilesRecursive(full));
    } else if (entry.isFile()) {
      results.push(full);
    }
  }
  return results;
}

describe('Diagnostics Sanitization, Zero Telemetry & Platform Independence (AC-0-10 / AC-G-01)', () => {
  it('redacts runtime auth tokens, Bearer headers, API keys, passwords, and OTPs', () => {
    const sanitizer = new LogSanitizer();
    const runtimeToken = 'a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90';
    sanitizer.registerSecret(runtimeToken);

    const sanitizedLine = sanitizer.sanitizeString(
      `Authorization: Bearer ${runtimeToken}; key=sk-proj-1234567890abcdef; password=MySecret123; 验证码=839201`
    );
    assert.equal(sanitizedLine.includes(runtimeToken), false);
    assert.equal(sanitizedLine.includes('sk-proj-1234567890abcdef'), false);
    assert.equal(sanitizedLine.includes('MySecret123'), false);
    assert.equal(sanitizedLine.includes('839201'), false);

    const sanitizedObj = sanitizer.sanitizeValue({
      authorization: `Bearer ${runtimeToken}`,
      apiKey: 'sk-test-secret-99999999',
      nested: { otp: '123456', safe: 'ok' },
    }) as Record<string, unknown>;

    assert.equal(sanitizedObj.authorization, '[REDACTED]');
    assert.equal(sanitizedObj.apiKey, '[REDACTED]');
    assert.equal((sanitizedObj.nested as Record<string, unknown>).otp, '[REDACTED]');
    assert.equal((sanitizedObj.nested as Record<string, unknown>).safe, 'ok');
  });

  it('rotates local diagnostic logs without exceeding bounds', () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'morphstage-diag-test-'));
    try {
      const logger = new DiagnosticsLogger({
        diagnosticsDir: tmpDir,
        maxFileSizeBytes: 300,
        maxRotatedFiles: 2,
      });

      for (let i = 0; i < 12; i += 1) {
        logger.info('rotation', `Diagnostic entry number ${i} with padding payload`);
      }

      assert.equal(fs.existsSync(path.join(tmpDir, 'kernel.jsonl')), true);
      assert.equal(fs.existsSync(path.join(tmpDir, 'kernel.jsonl.1')), true);
      const snapshot = logger.getSnapshot(5);
      assert.equal(snapshot.zeroTelemetry, true);
      assert.equal(snapshot.recentLogs.length, 5);
    } finally {
      fs.rmSync(tmpDir, { recursive: true, force: true });
    }
  });

  it('enforces Stage 0 architectural boundaries (platform-agnostic, zero telemetry, no AGPL)', () => {
    const testDir = path.dirname(fileURLToPath(import.meta.url));
    const kernelSrcDir = path.resolve(testDir, '../src');
    const builtinStageDir = path.resolve(testDir, '../../plugins-builtin/default-stage');

    const kernelFiles = listFilesRecursive(kernelSrcDir);
    assert.ok(kernelFiles.length > 0);
    for (const file of kernelFiles) {
      const content = fs.readFileSync(file, 'utf8');
      assert.doesNotMatch(
        content,
        /\b(android\.|androidx\.|dalvik\.|com\.android\.)/,
        `Platform independence violation in ${file}`
      );
      assert.doesNotMatch(
        content,
        /(sentry\.io|mixpanel|google-analytics|amplitude|segment\.io|posthog)/i,
        `Telemetry reference forbidden in ${file}`
      );
      assert.doesNotMatch(
        content,
        /dsh-go/i,
        `AGPL dsh-go reference forbidden in ${file}`
      );
    }

    const stageFiles = listFilesRecursive(builtinStageDir);
    assert.ok(stageFiles.length > 0);
    for (const file of stageFiles) {
      const content = fs.readFileSync(file, 'utf8');
      assert.doesNotMatch(
        content,
        /https?:\/\/(?!127\.0\.0\.1|localhost)/i,
        `Default stage must be 100% offline with zero external URLs (${file})`
      );
    }

    // Stage 0 architectural stub invariants
    const mcpHub = new Stage0McpHubStub();
    assert.equal(mcpHub.isStageAuthorized('main-stage'), true);
    assert.equal(mcpHub.isStageAuthorized('isolated-browser'), false);

    const pluginHost = new Stage0PluginHostStub();
    assert.equal(pluginHost.listSlots().length, 6);
  });
});
