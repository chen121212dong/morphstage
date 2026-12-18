import fs from 'node:fs';
import http from 'node:http';
import type { AddressInfo } from 'node:net';
import type { KernelConfig } from '../config.ts';
import { KERNEL_VERSION } from '../protocol/types.ts';
import type { HealthResponse, KernelStatusResponse } from '../protocol/types.ts';
import { DiagnosticsLogger } from '../diagnostics/logger.ts';
import { StoragePartitionManager } from '../storage/partitions.ts';
import { WorkspaceGitManager } from '../storage/git-manager.ts';
import { Stage0PluginHostStub } from '../plugin-host/index.ts';
import { Stage0AgentBackendsStub } from '../agent-backends/index.ts';
import { Stage0McpHubStub } from '../mcp-hub/index.ts';
import { TokenManager } from './auth.ts';
import { KernelWebSocketHub } from './websocket.ts';
import { HotReloadWatcher } from './hot-reload.ts';
import { StageAssetResolver } from './stage-assets.ts';

const MAX_BODY_BYTES = 256 * 1024;

export interface StartedKernelInfo {
  host: string;
  port: number;
  baseUrl: string;
  wsUrl: string;
}

export class MorphStageKernelServer {
  public readonly config: KernelConfig;
  public readonly partitions: StoragePartitionManager;
  public readonly logger: DiagnosticsLogger;
  public readonly git: WorkspaceGitManager;
  public readonly tokenManager: TokenManager;
  public readonly wsHub: KernelWebSocketHub;
  public readonly hotReload: HotReloadWatcher;
  public readonly stageAssets: StageAssetResolver;
  public readonly pluginHost: Stage0PluginHostStub;
  public readonly agentBackends: Stage0AgentBackendsStub;
  public readonly mcpHub: Stage0McpHubStub;

  private readonly server: http.Server;
  private readonly startedAtMs: number;
  private boundInfo: StartedKernelInfo | null = null;

  constructor(config: KernelConfig) {
    this.config = config;
    this.startedAtMs = Date.now();

    this.partitions = new StoragePartitionManager(config.partitions);
    this.partitions.ensureAllDirectories();

    this.logger = new DiagnosticsLogger({
      diagnosticsDir: this.partitions.paths.diagnostics,
    });
    this.tokenManager = new TokenManager(config.authToken, this.logger.getSanitizer());
    this.git = new WorkspaceGitManager(this.partitions, this.logger);
    this.pluginHost = new Stage0PluginHostStub();
    this.agentBackends = new Stage0AgentBackendsStub();
    this.mcpHub = new Stage0McpHubStub();
    this.stageAssets = new StageAssetResolver(this.partitions.paths.shell, config.builtinStageDir);

    this.wsHub = new KernelWebSocketHub(this.tokenManager, this.logger, (client) => {
      client.sendEnvelope(
        this.wsHub.createEnvelope('kernel.ready', {
          version: KERNEL_VERSION,
          uptimeMs: Date.now() - this.startedAtMs,
          hotReload: this.hotReload.getSummary(),
        })
      );
    });

    this.hotReload = new HotReloadWatcher({
      watchDirs: [this.partitions.paths.shell, this.partitions.paths.plugins],
      debounceMs: config.hotReloadDebounceMs,
      logger: this.logger,
      onReload: (payload) => {
        this.wsHub.broadcast('stage.reload', payload);
      },
    });

    this.server = http.createServer((req, res) => {
      void this.handleHttpRequest(req, res);
    });

    this.server.on('upgrade', (req, socket, head) => {
      this.wsHub.handleUpgrade(req, socket, head);
    });
  }

  public async start(): Promise<StartedKernelInfo> {
    const startBegin = Date.now();
    this.git.ensureInitialized();
    if (this.config.enableHotReload) {
      this.hotReload.start();
    }

    await new Promise<void>((resolve, reject) => {
      const onError = (err: Error) => {
        this.server.off('listening', onListening);
        reject(err);
      };
      const onListening = () => {
        this.server.off('error', onError);
        resolve();
      };
      this.server.once('error', onError);
      this.server.once('listening', onListening);
      this.server.listen(this.config.port, this.config.host);
    });

    const address = this.server.address() as AddressInfo;
    const host = address.address === '::' ? '127.0.0.1' : address.address;
    const port = address.port;
    this.boundInfo = {
      host,
      port,
      baseUrl: `http://${host}:${port}`,
      wsUrl: `ws://${host}:${port}/ws`,
    };

    this.logger.recordStartupComplete(Date.now() - startBegin);
    this.logger.info('server', 'MorphStage Linux kernel listening', {
      baseUrl: this.boundInfo.baseUrl,
      wsUrl: this.boundInfo.wsUrl,
    });

    return this.boundInfo;
  }

  public async stop(): Promise<void> {
    this.hotReload.stop();
    this.wsHub.closeAll();
    if (!this.server.listening) {
      return;
    }
    await new Promise<void>((resolve, reject) => {
      this.server.close((err) => (err ? reject(err) : resolve()));
    });
    this.logger.info('server', 'MorphStage Linux kernel stopped');
  }

  public getBoundInfo(): StartedKernelInfo | null {
    return this.boundInfo;
  }

  private async handleHttpRequest(req: http.IncomingMessage, res: http.ServerResponse): Promise<void> {
    const method = (req.method ?? 'GET').toUpperCase();
    const rawUrl = req.url ?? '/';
    const rawPathname = rawUrl.split('?')[0] ?? '/';
    const parsedUrl = new URL(rawUrl, 'http://127.0.0.1');
    const pathname = parsedUrl.pathname;

    try {
      // Stage static assets (/stage and /stage/*): accept Bearer header OR HttpOnly session cookie
      // Inspect rawPathname so encoded or unnormalized dot-segments under /stage/ are explicitly rejected with 403.
      if (rawPathname === '/stage' || rawPathname.startsWith('/stage/')) {
        if (!this.tokenManager.verifyStageRequest(req)) {
          this.sendUnauthorized(res, rawPathname);
          return;
        }
        if (rawPathname === '/stage') {
          res.writeHead(302, { Location: '/stage/' });
          res.end();
          return;
        }
        if (method !== 'GET' && method !== 'HEAD') {
          this.sendJson(res, 405, { error: 'METHOD_NOT_ALLOWED', message: 'Only GET/HEAD allowed for /stage/*' });
          return;
        }
        this.serveStageAsset(rawPathname, method, res);
        return;
      }

      // Stage session bootstrap: strictly requires Bearer token (issues HttpOnly SameSite=Strict cookie)
      if (pathname === '/api/v1/stage/session' && method === 'POST') {
        if (!this.tokenManager.verifyRequestBearer(req)) {
          this.sendUnauthorized(res, pathname);
          return;
        }
        const { cookieHeader, expiresAt } = this.tokenManager.issueStageSessionCookie();
        res.setHeader('Set-Cookie', cookieHeader);
        this.sendJson(res, 200, { ok: true, expiresAt });
        return;
      }

      // Read-only kernel telemetry accessible via Bearer token OR Bearer-minted stage session cookie
      if (
        method === 'GET' &&
        (pathname === '/api/v1/health' || pathname === '/api/v1/status' || pathname === '/api/v1/git/status')
      ) {
        if (!this.tokenManager.verifyStageRequest(req)) {
          this.sendUnauthorized(res, pathname);
          return;
        }
        if (pathname === '/api/v1/health') {
          const payload: HealthResponse = {
            ok: true,
            status: 'ready',
            version: KERNEL_VERSION,
            uptimeMs: Date.now() - this.startedAtMs,
            pid: process.pid,
            platform: process.platform,
            arch: process.arch,
          };
          this.sendJson(res, 200, payload);
          return;
        }
        if (pathname === '/api/v1/status') {
          const gitSummary = this.git.getStatus();
          const payload: KernelStatusResponse = {
            status: 'ready',
            version: KERNEL_VERSION,
            uptimeMs: Date.now() - this.startedAtMs,
            kernelUrl: this.boundInfo?.baseUrl ?? `http://${this.config.host}:${this.config.port}`,
            partitions: this.partitions.paths,
            git: {
              initialized: gitSummary.initialized,
              branch: gitSummary.branch,
              headCommit: gitSummary.headCommit,
              clean: gitSummary.clean,
            },
            hotReload: this.hotReload.getSummary(),
            stages: {
              pluginHost: this.pluginHost.stage,
              agentBackends: this.agentBackends.stage,
              mcpHub: this.mcpHub.stage,
            },
          };
          this.sendJson(res, 200, payload);
          return;
        }
        if (pathname === '/api/v1/git/status') {
          this.sendJson(res, 200, this.git.getStatus());
          return;
        }
      }

      // All other /api/v1/* endpoints strictly require Bearer token
      if (pathname.startsWith('/api/v1/')) {
        if (!this.tokenManager.verifyRequestBearer(req)) {
          this.sendUnauthorized(res, pathname);
          return;
        }

        if (pathname === '/api/v1/git/log' && method === 'GET') {
          const rawLimit = parsedUrl.searchParams.get('limit') ?? '20';
          const limit = Number.parseInt(rawLimit, 10) || 20;
          this.sendJson(res, 200, { commits: this.git.getLog(limit) });
          return;
        }

        if (pathname === '/api/v1/git/commit' && method === 'POST') {
          const body = await this.readJsonBody(req);
          const message = typeof body.message === 'string' ? body.message : undefined;
          const result = this.git.autoCommit(message);
          if (result.committed) {
            this.wsHub.broadcast('git.updated', {
              action: 'commit',
              hash: result.hash,
              message: result.message,
            });
          }
          this.sendJson(res, 200, result);
          return;
        }

        if (pathname === '/api/v1/git/rollback' && method === 'POST') {
          const body = await this.readJsonBody(req);
          const target = typeof body.target === 'string' ? body.target : undefined;
          const result = this.git.rollback(target);
          this.wsHub.broadcast('git.updated', {
            action: 'rollback',
            previousCommit: result.previousCommit,
            currentCommit: result.currentCommit,
          });
          this.hotReload.triggerManualReload('git-rollback', this.partitions.paths.workspace);
          this.sendJson(res, 200, result);
          return;
        }

        if (pathname === '/api/v1/stage/reload' && method === 'POST') {
          const body = await this.readJsonBody(req);
          const reason = typeof body.reason === 'string' ? body.reason : 'manual';
          const payload = this.hotReload.triggerManualReload(reason, this.partitions.paths.shell);
          this.sendJson(res, 200, { ok: true, reload: payload });
          return;
        }

        if (pathname === '/api/v1/diagnostics' && method === 'GET') {
          const rawLimit = parsedUrl.searchParams.get('limit') ?? '50';
          const limit = Number.parseInt(rawLimit, 10) || 50;
          this.sendJson(res, 200, this.logger.getSnapshot(limit));
          return;
        }

        this.sendJson(res, 404, { error: 'NOT_FOUND', message: `Unknown endpoint: ${method} ${pathname}` });
        return;
      }

      // Reject any unknown unauthenticated root/other path without leaking internals
      if (!this.tokenManager.verifyRequestBearer(req)) {
        this.sendUnauthorized(res, pathname);
        return;
      }
      this.sendJson(res, 404, { error: 'NOT_FOUND', message: `Unknown route: ${pathname}` });
    } catch (err) {
      const message = err instanceof Error ? err.message : 'Internal server error';
      const statusCode =
        err instanceof HttpInputError ? err.statusCode : 500;
      this.logger.error('http', 'Request handling error', {
        method,
        pathname,
        statusCode,
        error: message,
      });
      this.sendJson(res, statusCode, {
        error: statusCode === 400 ? 'BAD_REQUEST' : statusCode === 413 ? 'PAYLOAD_TOO_LARGE' : 'INTERNAL_ERROR',
        message: this.logger.getSanitizer().sanitizeString(message),
      });
    }
  }

  private serveStageAsset(pathname: string, method: string, res: http.ServerResponse): void {
    const resolved = this.stageAssets.resolve(pathname);
    if (resolved === 'FORBIDDEN') {
      this.logger.warn('stage', 'Blocked path traversal attempt', { pathname });
      this.sendJson(res, 403, { error: 'FORBIDDEN', message: 'Invalid stage asset path' });
      return;
    }
    if (!resolved) {
      this.sendJson(res, 404, { error: 'NOT_FOUND', message: `Stage asset not found: ${pathname}` });
      return;
    }

    const content = fs.readFileSync(resolved.filePath);
    res.writeHead(200, {
      'Content-Type': resolved.contentType,
      'Content-Length': content.length,
      'Cache-Control': 'no-store, no-cache, must-revalidate',
      'X-Content-Type-Options': 'nosniff',
      'X-MorphStage-Asset-Source': resolved.source,
    });
    if (method === 'HEAD') {
      res.end();
    } else {
      res.end(content);
    }
  }

  private sendUnauthorized(res: http.ServerResponse, pathname: string): void {
    this.logger.warn('auth', 'Rejected unauthorized HTTP request', { pathname });
    this.sendJson(res, 401, {
      error: 'UNAUTHORIZED',
      message: 'Missing or invalid auth token',
    });
  }

  private sendJson(res: http.ServerResponse, statusCode: number, body: unknown): void {
    const json = JSON.stringify(body);
    res.writeHead(statusCode, {
      'Content-Type': 'application/json; charset=utf-8',
      'Content-Length': Buffer.byteLength(json, 'utf8'),
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
    });
    res.end(json);
  }

  private async readJsonBody(req: http.IncomingMessage): Promise<Record<string, unknown>> {
    const chunks: Buffer[] = [];
    let totalBytes = 0;

    for await (const chunk of req) {
      const buf = typeof chunk === 'string' ? Buffer.from(chunk, 'utf8') : (chunk as Buffer);
      totalBytes += buf.length;
      if (totalBytes > MAX_BODY_BYTES) {
        throw new HttpInputError(413, 'Request body exceeds maximum size');
      }
      chunks.push(buf);
    }

    const raw = Buffer.concat(chunks).toString('utf8').trim();
    if (!raw) {
      return {};
    }

    let parsed: unknown;
    try {
      parsed = JSON.parse(raw);
    } catch {
      throw new HttpInputError(400, 'Request body must be valid JSON');
    }

    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new HttpInputError(400, 'Request body must be a JSON object');
    }
    return parsed as Record<string, unknown>;
  }
}

class HttpInputError extends Error {
  public readonly statusCode: number;

  constructor(statusCode: number, message: string) {
    super(message);
    this.statusCode = statusCode;
  }
}
