import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { describe, it } from 'node:test';
import { resolvePartitions } from '../src/config.ts';
import { StoragePartitionManager } from '../src/storage/partitions.ts';
import { startTestKernel } from './helpers.ts';

describe('Storage Partition Separation & Git Rollback (AC-0-07 / AC-0-11)', () => {
  it('rejects overlapping /data or /home/user inside /workspace or rootfs-base', () => {
    const rootDir = fs.mkdtempSync(path.join(os.tmpdir(), 'morphstage-part-test-'));
    try {
      const badDataPartitions = resolvePartitions(rootDir, {
        MORPHSTAGE_DATA_DIR: path.join(rootDir, 'workspace', 'data'),
      });
      assert.throws(() => new StoragePartitionManager(badDataPartitions), /Partition isolation violation/);

      const badHomePartitions = resolvePartitions(rootDir, {
        MORPHSTAGE_HOME_DIR: path.join(rootDir, 'runtime', 'rootfs-base', 'home'),
      });
      assert.throws(() => new StoragePartitionManager(badHomePartitions), /Partition isolation violation/);
    } finally {
      fs.rmSync(rootDir, { recursive: true, force: true });
    }
  });

  it('preserves /home/user and /data when replacing rootfs-base atomically', () => {
    const rootDir = fs.mkdtempSync(path.join(os.tmpdir(), 'morphstage-rootfs-test-'));
    try {
      const mgr = new StoragePartitionManager(resolvePartitions(rootDir, {}));
      mgr.ensureAllDirectories();

      fs.writeFileSync(path.join(mgr.paths.rootfsBase, 'VERSION'), 'ubuntu-24.04-v1', 'utf8');
      const userOAuthFile = path.join(mgr.paths.homeUser, '.claude', 'oauth.json');
      fs.mkdirSync(path.dirname(userOAuthFile), { recursive: true });
      fs.writeFileSync(userOAuthFile, '{"account":"kept"}', 'utf8');

      const chatDataFile = path.join(mgr.paths.data, 'chat-history.json');
      fs.writeFileSync(chatDataFile, '[{"msg":"persistent"}]', 'utf8');

      // Stage new rootfs-base outside existing partitions
      const stagedRootfs = path.join(rootDir, 'runtime', 'downloads', 'staged-rootfs-v2');
      fs.mkdirSync(stagedRootfs, { recursive: true });
      fs.writeFileSync(path.join(stagedRootfs, 'VERSION'), 'ubuntu-24.04-v2', 'utf8');

      const swap = mgr.replaceRootfsBase(stagedRootfs);
      assert.equal(fs.readFileSync(path.join(mgr.paths.rootfsBase, 'VERSION'), 'utf8'), 'ubuntu-24.04-v2');
      assert.ok(swap.backupPath && fs.existsSync(path.join(swap.backupPath, 'VERSION')));
      assert.equal(fs.readFileSync(userOAuthFile, 'utf8'), '{"account":"kept"}');
      assert.equal(fs.readFileSync(chatDataFile, 'utf8'), '[{"msg":"persistent"}]');

      // Sensitive auth path detection
      assert.equal(mgr.isSensitiveAuthPath(userOAuthFile), true);
      assert.equal(mgr.isSensitiveAuthPath(path.join(mgr.paths.homeUser, '.ssh', 'id_ed25519')), true);
      assert.equal(mgr.isSensitiveAuthPath(path.join(mgr.paths.homeUser, 'projects', 'readme.md')), false);
    } finally {
      fs.rmSync(rootDir, { recursive: true, force: true });
    }
  });

  it('auto-commits workspace changes and rolls back /workspace while keeping /data and /home/user intact', async () => {
    const ctx = await startTestKernel({ enableHotReload: false });
    try {
      const authHeaders = {
        Authorization: `Bearer ${ctx.token}`,
        'Content-Type': 'application/json',
      };

      // Populate persistent /data/ and /home/user/
      const persistentNote = path.join(ctx.kernel.partitions.paths.data, 'notes.txt');
      fs.writeFileSync(persistentNote, 'NEVER_DELETE_THIS_USER_DATA', 'utf8');

      const oauthState = path.join(ctx.kernel.partitions.paths.homeUser, '.codex', 'auth.json');
      fs.mkdirSync(path.dirname(oauthState), { recursive: true });
      fs.writeFileSync(oauthState, '{"login":"active"}', 'utf8');

      // Write good v1 workspace shell code and auto-commit
      const shellFile = path.join(ctx.kernel.partitions.paths.shell, 'app.js');
      fs.writeFileSync(shellFile, 'export const version = "v1-good";\n', 'utf8');

      const commit1Res = await fetch(`${ctx.info.baseUrl}/api/v1/git/commit`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ message: 'feat(shell): save good v1' }),
      });
      assert.equal(commit1Res.status, 200);
      const commit1 = (await commit1Res.json()) as { committed: boolean; hash: string };
      assert.equal(commit1.committed, true);
      assert.ok(commit1.hash);

      // Simulate broken agent edit + untracked junk file in /workspace/plugins/
      fs.writeFileSync(shellFile, 'BROKEN SYNTAX {{{{', 'utf8');
      const badPlugin = path.join(ctx.kernel.partitions.paths.plugins, 'broken.js');
      fs.writeFileSync(badPlugin, 'throw new Error("crash")', 'utf8');

      // One-click rollback should restore v1 and clean untracked workspace files
      const rb1Res = await fetch(`${ctx.info.baseUrl}/api/v1/git/rollback`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({}),
      });
      assert.equal(rb1Res.status, 200);
      const rb1 = (await rb1Res.json()) as { rolledBack: boolean; currentCommit: string };
      assert.equal(rb1.rolledBack, true);
      assert.equal(rb1.currentCommit, commit1.hash);
      assert.equal(fs.readFileSync(shellFile, 'utf8'), 'export const version = "v1-good";\n');
      assert.equal(fs.existsSync(badPlugin), false);

      // Verify /data/ and /home/user/ are completely untouched!
      assert.equal(fs.readFileSync(persistentNote, 'utf8'), 'NEVER_DELETE_THIS_USER_DATA');
      assert.equal(fs.readFileSync(oauthState, 'utf8'), '{"login":"active"}');

      // Commit a bad v2 and verify clean-tree rollback reverts to v1 (HEAD~1)
      fs.writeFileSync(shellFile, 'export const version = "v2-bad";\n', 'utf8');
      const commit2Res = await fetch(`${ctx.info.baseUrl}/api/v1/git/commit`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({ message: 'feat(shell): bad v2' }),
      });
      assert.equal(commit2Res.status, 200);

      const rb2Res = await fetch(`${ctx.info.baseUrl}/api/v1/git/rollback`, {
        method: 'POST',
        headers: authHeaders,
        body: JSON.stringify({}),
      });
      assert.equal(rb2Res.status, 200);
      const rb2 = (await rb2Res.json()) as { rolledBack: boolean; currentCommit: string };
      assert.equal(rb2.currentCommit, commit1.hash);
      assert.equal(fs.readFileSync(shellFile, 'utf8'), 'export const version = "v1-good";\n');
      assert.equal(fs.readFileSync(persistentNote, 'utf8'), 'NEVER_DELETE_THIS_USER_DATA');

      // Verify git log endpoint
      const logRes = await fetch(`${ctx.info.baseUrl}/api/v1/git/log?limit=5`, {
        headers: { Authorization: `Bearer ${ctx.token}` },
      });
      assert.equal(logRes.status, 200);
      const logBody = (await logRes.json()) as { commits: Array<{ hash: string }> };
      assert.ok(logBody.commits.length >= 2);
    } finally {
      await ctx.cleanup();
    }
  });
});
