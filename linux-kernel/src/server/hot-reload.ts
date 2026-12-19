import fs from 'node:fs';
import path from 'node:path';
import type { HotReloadSummary, StageReloadPayload } from '../protocol/types.ts';
import type { DiagnosticsLogger } from '../diagnostics/logger.ts';

export interface HotReloadWatcherOptions {
  watchDirs: string[];
  debounceMs: number;
  logger: DiagnosticsLogger;
  onReload: (payload: StageReloadPayload) => void;
}

export class HotReloadWatcher {
  private readonly watchDirs: string[];
  private readonly debounceMs: number;
  private readonly logger: DiagnosticsLogger;
  private readonly onReload: (payload: StageReloadPayload) => void;
  private readonly watchers: fs.FSWatcher[] = [];
  private debounceTimer: NodeJS.Timeout | null = null;
  private pendingPath: string | null = null;
  private suppressedUntilMs = 0;
  private enabled = false;
  private reloadCount = 0;
  private lastReloadAt: number | null = null;

  constructor(options: HotReloadWatcherOptions) {
    this.watchDirs = options.watchDirs.map((dir) => path.resolve(dir));
    this.debounceMs = options.debounceMs;
    this.logger = options.logger;
    this.onReload = options.onReload;
  }

  public start(): void {
    if (this.enabled) {
      return;
    }
    for (const dir of this.watchDirs) {
      fs.mkdirSync(dir, { recursive: true });
      try {
        const watcher = fs.watch(dir, { recursive: true }, (_eventType, filename) => {
          const changed = filename ? path.join(dir, filename.toString()) : dir;
          this.scheduleReload(changed);
        });
        watcher.on('error', (err) => {
          this.logger.warn('hot-reload', 'File watcher error', {
            dir,
            error: err.message,
          });
        });
        this.watchers.push(watcher);
      } catch {
        // Fallback to non-recursive watch on Linux kernels or PRoot without recursive fs.watch
        try {
          const watcher = fs.watch(dir, (_eventType, filename) => {
            const changed = filename ? path.join(dir, filename.toString()) : dir;
            this.scheduleReload(changed);
          });
          watcher.on('error', (err) => {
            this.logger.warn('hot-reload', 'Fallback file watcher error', {
              dir,
              error: err.message,
            });
          });
          this.watchers.push(watcher);
        } catch (fallbackErr) {
          this.logger.warn('hot-reload', 'File watcher unavailable; manual reload endpoint remains active', {
            dir,
            error: fallbackErr instanceof Error ? fallbackErr.message : String(fallbackErr),
          });
        }
      }
    }
    this.enabled = true;
    this.logger.info('hot-reload', 'Hot reload watcher started', {
      watchedDirs: this.watchDirs,
      debounceMs: this.debounceMs,
    });
  }

  public stop(): void {
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = null;
    }
    for (const watcher of this.watchers) {
      watcher.close();
    }
    this.watchers.length = 0;
    this.enabled = false;
  }

  public triggerManualReload(reason = 'manual', changedPath = ''): StageReloadPayload {
    this.reloadCount += 1;
    const timestamp = Date.now();
    this.lastReloadAt = timestamp;
    const payload: StageReloadPayload = {
      reason,
      changedPath,
      reloadCount: this.reloadCount,
      timestamp,
    };
    this.logger.info('hot-reload', 'Broadcasting stage reload', {
      reason,
      changedPath,
      reloadCount: this.reloadCount,
    });
    this.onReload(payload);
    return payload;
  }

  public getSummary(): HotReloadSummary {
    return {
      enabled: this.enabled,
      watchedDirs: [...this.watchDirs],
      reloadCount: this.reloadCount,
      lastReloadAt: this.lastReloadAt,
    };
  }

  /** Temporarily suppresses automatic fs.watch reloads (e.g. around explicit git-rollback). */
  public suppressAutoReload(durationMs = 500): void {
    this.suppressedUntilMs = Math.max(this.suppressedUntilMs, Date.now() + Math.max(0, durationMs));
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
      this.debounceTimer = null;
      this.pendingPath = null;
    }
  }

  private scheduleReload(changedPath: string): void {
    if (Date.now() < this.suppressedUntilMs) {
      return;
    }
    const normalized = changedPath.replace(/\\/g, '/');
    if (shouldIgnoreWatchPath(normalized)) {
      return;
    }
    this.pendingPath = changedPath;
    if (this.debounceTimer) {
      clearTimeout(this.debounceTimer);
    }
    this.debounceTimer = setTimeout(() => {
      this.debounceTimer = null;
      const targetPath = this.pendingPath ?? '';
      this.pendingPath = null;
      if (Date.now() < this.suppressedUntilMs) {
        return;
      }
      this.triggerManualReload('file-change', targetPath);
    }, this.debounceMs);
  }
}

function shouldIgnoreWatchPath(normalizedPath: string): boolean {
  const lower = normalizedPath.toLowerCase();
  if (
    lower.includes('/.git/') ||
    lower.endsWith('/.git') ||
    lower.includes('/node_modules/') ||
    lower.endsWith('/node_modules')
  ) {
    return true;
  }
  const baseName = lower.split('/').pop() ?? '';
  return (
    baseName.endsWith('.swp') ||
    baseName.endsWith('.swo') ||
    baseName.endsWith('.tmp') ||
    baseName.endsWith('.part') ||
    baseName.endsWith('~') ||
    baseName === '.ds_store'
  );
}
