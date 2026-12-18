import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import type { PartitionPaths } from './protocol/types.ts';

export interface KernelConfig {
  host: string;
  port: number;
  authToken: string;
  tokenFilePath?: string;
  partitions: PartitionPaths;
  builtinStageDir: string;
  enableHotReload: boolean;
  hotReloadDebounceMs: number;
  allowRemoteBind: boolean;
}

const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '::1']);

export function resolveDefaultBuiltinStageDir(): string {
  const currentDir = path.dirname(fileURLToPath(import.meta.url));
  return path.resolve(currentDir, '../..', 'plugins-builtin', 'default-stage');
}

export function generateAuthToken(): string {
  return crypto.randomBytes(32).toString('hex');
}

export function isLoopbackHost(host: string): boolean {
  return LOOPBACK_HOSTS.has(host.trim().toLowerCase());
}

export function resolvePartitions(rootDir: string, env: NodeJS.ProcessEnv = process.env): PartitionPaths {
  const resolvedRoot = path.resolve(rootDir);
  const workspace = path.resolve(env.MORPHSTAGE_WORKSPACE_DIR ?? path.join(resolvedRoot, 'workspace'));
  return {
    rootfsBase: path.resolve(env.MORPHSTAGE_ROOTFS_DIR ?? path.join(resolvedRoot, 'runtime', 'rootfs-base')),
    workspace,
    plugins: path.resolve(env.MORPHSTAGE_PLUGINS_DIR ?? path.join(workspace, 'plugins')),
    shell: path.resolve(env.MORPHSTAGE_SHELL_DIR ?? path.join(workspace, 'shell')),
    data: path.resolve(env.MORPHSTAGE_DATA_DIR ?? path.join(resolvedRoot, 'data')),
    homeUser: path.resolve(env.MORPHSTAGE_HOME_DIR ?? path.join(resolvedRoot, 'home', 'user')),
    diagnostics: path.resolve(env.MORPHSTAGE_DIAGNOSTICS_DIR ?? path.join(resolvedRoot, 'diagnostics')),
  };
}

export function loadConfigFromEnv(env: NodeJS.ProcessEnv = process.env): KernelConfig {
  const host = (env.MORPHSTAGE_HOST ?? '127.0.0.1').trim();
  const allowRemoteBind = env.MORPHSTAGE_ALLOW_REMOTE_BIND === '1' || env.MORPHSTAGE_ALLOW_REMOTE_BIND === 'true';

  if (!allowRemoteBind && !isLoopbackHost(host)) {
    throw new Error(
      `Refusing to bind non-loopback host "${host}" without explicit MORPHSTAGE_ALLOW_REMOTE_BIND=1 (security boundary).`
    );
  }

  const rawPort = env.MORPHSTAGE_PORT ?? '18765';
  const port = Number.parseInt(rawPort, 10);
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    throw new Error(`Invalid MORPHSTAGE_PORT value: ${rawPort}`);
  }

  const rootDir = env.MORPHSTAGE_ROOT_DIR ?? path.join(process.cwd(), '.morphstage-runtime');
  const partitions = resolvePartitions(rootDir, env);

  const authToken = env.MORPHSTAGE_AUTH_TOKEN && env.MORPHSTAGE_AUTH_TOKEN.trim().length > 0
    ? env.MORPHSTAGE_AUTH_TOKEN.trim()
    : generateAuthToken();

  const tokenFilePath = env.MORPHSTAGE_TOKEN_FILE?.trim() || undefined;
  if (tokenFilePath) {
    const dir = path.dirname(tokenFilePath);
    fs.mkdirSync(dir, { recursive: true });
    fs.writeFileSync(tokenFilePath, authToken, { mode: 0o600, encoding: 'utf8' });
    try {
      fs.chmodSync(tokenFilePath, 0o600);
    } catch {
      // Best-effort on platforms where POSIX chmod is restricted
    }
  }

  const builtinStageDir = path.resolve(
    env.MORPHSTAGE_BUILTIN_STAGE_DIR ?? resolveDefaultBuiltinStageDir()
  );

  const enableHotReload = env.MORPHSTAGE_HOT_RELOAD !== '0' && env.MORPHSTAGE_HOT_RELOAD !== 'false';
  const rawDebounce = env.MORPHSTAGE_HOT_RELOAD_DEBOUNCE_MS ?? '150';
  const hotReloadDebounceMs = Math.max(20, Number.parseInt(rawDebounce, 10) || 150);

  return {
    host,
    port,
    authToken,
    tokenFilePath,
    partitions,
    builtinStageDir,
    enableHotReload,
    hotReloadDebounceMs,
    allowRemoteBind,
  };
}
