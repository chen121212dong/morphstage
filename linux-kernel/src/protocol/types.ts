/**
 * Shared Stage 0 HTTP/WebSocket protocol types.
 * Strictly platform-agnostic (no Android API references) for Stage 4 Windows portability.
 */

export const KERNEL_VERSION = '0.1.0-stage0';

export type KernelEventType =
  | 'kernel.ready'
  | 'kernel.status'
  | 'stage.reload'
  | 'git.updated'
  | 'ping'
  | 'pong'
  | 'error'
  // Reserved for Stage 1 unified card event stream
  | 'agent.text'
  | 'agent.tool_call'
  | 'agent.diff'
  | 'agent.approval';

export interface KernelEventEnvelope<TPayload = Record<string, unknown>> {
  id: string;
  seq?: number;
  type: KernelEventType;
  timestamp: number;
  sessionId?: string;
  payload: TPayload;
}

export interface ApiErrorBody {
  error: string;
  message: string;
}

export interface HealthResponse {
  ok: true;
  status: 'ready';
  version: string;
  uptimeMs: number;
  pid: number;
  platform: NodeJS.Platform;
  arch: string;
}

export interface PartitionPaths {
  rootfsBase: string;
  workspace: string;
  plugins: string;
  shell: string;
  data: string;
  homeUser: string;
  diagnostics: string;
}

export interface GitStatusSummary {
  initialized: boolean;
  branch: string;
  headCommit: string | null;
  clean: boolean;
  changedFiles?: string[];
}

export interface GitCommitEntry {
  hash: string;
  shortHash: string;
  message: string;
  timestamp: string;
}

export interface HotReloadSummary {
  enabled: boolean;
  watchedDirs: string[];
  reloadCount: number;
  lastReloadAt: number | null;
}

export interface KernelStatusResponse {
  status: 'ready';
  version: string;
  uptimeMs: number;
  kernelUrl: string;
  partitions: PartitionPaths;
  git: {
    initialized: boolean;
    branch: string;
    headCommit: string | null;
    clean: boolean;
  };
  hotReload: HotReloadSummary;
  stages: {
    pluginHost: 'stub-stage0';
    agentBackends: 'stub-stage0';
    mcpHub: 'stub-stage0';
  };
}

export interface StageReloadPayload {
  reason: string;
  changedPath: string;
  reloadCount: number;
  timestamp: number;
}

export interface DiagnosticLogEntry {
  timestamp: string;
  level: 'debug' | 'info' | 'warn' | 'error';
  category: string;
  message: string;
  meta?: Record<string, unknown>;
}

export interface DiagnosticsSnapshot {
  version: string;
  uptimeMs: number;
  startedAt: string;
  startupDurationMs: number;
  platform: NodeJS.Platform;
  arch: string;
  nodeVersion: string;
  memoryUsage: {
    rss: number;
    heapTotal: number;
    heapUsed: number;
  };
  zeroTelemetry: true;
  recentLogs: DiagnosticLogEntry[];
}
