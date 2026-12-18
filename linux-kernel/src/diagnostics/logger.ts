import fs from 'node:fs';
import path from 'node:path';
import { KERNEL_VERSION } from '../protocol/types.ts';
import type { DiagnosticLogEntry, DiagnosticsSnapshot } from '../protocol/types.ts';
import { LogSanitizer } from './sanitizer.ts';

export interface DiagnosticsLoggerOptions {
  diagnosticsDir: string;
  maxFileSizeBytes?: number;
  maxRotatedFiles?: number;
  maxInMemoryEntries?: number;
  sanitizer?: LogSanitizer;
}

const DEFAULT_MAX_FILE_SIZE_BYTES = 512 * 1024; // 512 KB per rolling file
const DEFAULT_MAX_ROTATED_FILES = 5;
const DEFAULT_MAX_MEMORY_ENTRIES = 200;

export class DiagnosticsLogger {
  private readonly diagnosticsDir: string;
  private readonly logFilePath: string;
  private readonly maxFileSizeBytes: number;
  private readonly maxRotatedFiles: number;
  private readonly maxInMemoryEntries: number;
  private readonly sanitizer: LogSanitizer;
  private readonly recentEntries: DiagnosticLogEntry[] = [];
  private readonly startedAtMs: number;
  private startupDurationMs = 0;

  constructor(options: DiagnosticsLoggerOptions) {
    this.diagnosticsDir = path.resolve(options.diagnosticsDir);
    this.logFilePath = path.join(this.diagnosticsDir, 'kernel.jsonl');
    this.maxFileSizeBytes = options.maxFileSizeBytes ?? DEFAULT_MAX_FILE_SIZE_BYTES;
    this.maxRotatedFiles = options.maxRotatedFiles ?? DEFAULT_MAX_ROTATED_FILES;
    this.maxInMemoryEntries = options.maxInMemoryEntries ?? DEFAULT_MAX_MEMORY_ENTRIES;
    this.sanitizer = options.sanitizer ?? new LogSanitizer();
    this.startedAtMs = Date.now();
    fs.mkdirSync(this.diagnosticsDir, { recursive: true });
  }

  public getSanitizer(): LogSanitizer {
    return this.sanitizer;
  }

  public recordStartupComplete(durationMs: number): void {
    this.startupDurationMs = Math.max(0, Math.round(durationMs));
    this.info('lifecycle', 'Kernel startup completed', { startupDurationMs: this.startupDurationMs });
  }

  public debug(category: string, message: string, meta?: Record<string, unknown>): void {
    this.log('debug', category, message, meta);
  }

  public info(category: string, message: string, meta?: Record<string, unknown>): void {
    this.log('info', category, message, meta);
  }

  public warn(category: string, message: string, meta?: Record<string, unknown>): void {
    this.log('warn', category, message, meta);
  }

  public error(category: string, message: string, meta?: Record<string, unknown>): void {
    this.log('error', category, message, meta);
  }

  public log(
    level: DiagnosticLogEntry['level'],
    category: string,
    message: string,
    meta?: Record<string, unknown>
  ): void {
    const entry: DiagnosticLogEntry = {
      timestamp: new Date().toISOString(),
      level,
      category: this.sanitizer.sanitizeString(category),
      message: this.sanitizer.sanitizeString(message),
      ...(meta ? { meta: this.sanitizer.sanitizeValue(meta) as Record<string, unknown> } : {}),
    };

    this.recentEntries.push(entry);
    if (this.recentEntries.length > this.maxInMemoryEntries) {
      this.recentEntries.shift();
    }

    this.appendToDisk(entry);
  }

  public getRecentLogs(limit = 50): DiagnosticLogEntry[] {
    const count = Math.max(1, Math.min(limit, this.maxInMemoryEntries));
    return this.recentEntries.slice(-count);
  }

  public getSnapshot(limit = 50): DiagnosticsSnapshot {
    const mem = process.memoryUsage();
    return {
      version: KERNEL_VERSION,
      uptimeMs: Date.now() - this.startedAtMs,
      startedAt: new Date(this.startedAtMs).toISOString(),
      startupDurationMs: this.startupDurationMs,
      platform: process.platform,
      arch: process.arch,
      nodeVersion: process.version,
      memoryUsage: {
        rss: mem.rss,
        heapTotal: mem.heapTotal,
        heapUsed: mem.heapUsed,
      },
      zeroTelemetry: true,
      recentLogs: this.getRecentLogs(limit),
    };
  }

  public getLogFilePath(): string {
    return this.logFilePath;
  }

  private appendToDisk(entry: DiagnosticLogEntry): void {
    try {
      fs.mkdirSync(this.diagnosticsDir, { recursive: true });
      const line = `${JSON.stringify(entry)}\n`;
      if (fs.existsSync(this.logFilePath)) {
        const stat = fs.statSync(this.logFilePath);
        if (stat.size + Buffer.byteLength(line, 'utf8') > this.maxFileSizeBytes) {
          this.rotateLogs();
        }
      }
      fs.appendFileSync(this.logFilePath, line, { encoding: 'utf8', mode: 0o600 });
    } catch {
      // Diagnostic disk write failures must never crash the kernel.
    }
  }

  private rotateLogs(): void {
    for (let i = this.maxRotatedFiles - 1; i >= 1; i -= 1) {
      const src = `${this.logFilePath}.${i}`;
      const dst = `${this.logFilePath}.${i + 1}`;
      if (fs.existsSync(src)) {
        fs.renameSync(src, dst);
      }
    }
    if (fs.existsSync(this.logFilePath)) {
      fs.renameSync(this.logFilePath, `${this.logFilePath}.1`);
    }
  }
}
