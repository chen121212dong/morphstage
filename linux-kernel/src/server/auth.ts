import crypto from 'node:crypto';
import type http from 'node:http';
import type { LogSanitizer } from '../diagnostics/sanitizer.ts';

export const STAGE_SESSION_COOKIE_NAME = 'morphstage_stage_session';
const DEFAULT_SESSION_TTL_MS = 12 * 60 * 60 * 1000; // 12 hours
const DEFAULT_MAX_STAGE_SESSIONS = 16;

interface StageSessionRecord {
  id: string;
  idBuf: Buffer;
  expiresAt: number;
}

export class TokenManager {
  private readonly authTokenBuf: Buffer;
  private readonly stageSessions = new Map<string, StageSessionRecord>();
  private readonly sessionTtlMs: number;
  private readonly maxSessions: number;
  private readonly sanitizer?: LogSanitizer;

  constructor(
    authToken: string,
    sanitizer?: LogSanitizer,
    sessionTtlMs = DEFAULT_SESSION_TTL_MS,
    maxSessions = DEFAULT_MAX_STAGE_SESSIONS
  ) {
    if (!authToken || authToken.trim().length < 16) {
      throw new Error('Auth token must be at least 16 characters');
    }
    this.authTokenBuf = Buffer.from(authToken.trim(), 'utf8');
    this.sessionTtlMs = sessionTtlMs;
    this.maxSessions = Math.max(1, maxSessions);
    this.sanitizer = sanitizer;
    this.sanitizer?.registerSecret(authToken.trim());
  }

  public verifyBearerToken(rawAuthHeader: string | string[] | undefined): boolean {
    const header = Array.isArray(rawAuthHeader) ? rawAuthHeader[0] : rawAuthHeader;
    if (!header) {
      return false;
    }
    const match = /^Bearer\s+(\S+)$/i.exec(header.trim());
    if (!match) {
      return false;
    }
    return this.constantTimeEquals(match[1], this.authTokenBuf);
  }

  public verifyRequestBearer(req: http.IncomingMessage): boolean {
    return this.verifyBearerToken(req.headers.authorization);
  }

  public issueStageSessionCookie(secure = false): { cookieHeader: string; expiresAt: number } {
    this.pruneExpiredSessions();
    const sessionId = crypto.randomBytes(24).toString('hex');
    const expiresAt = Date.now() + this.sessionTtlMs;

    // Enforce bounded LRU capacity to prevent unbounded memory & sanitizer growth
    while (this.stageSessions.size >= this.maxSessions) {
      const oldestKey = this.stageSessions.keys().next().value;
      if (oldestKey === undefined) {
        break;
      }
      this.evictSession(oldestKey);
    }

    this.stageSessions.set(sessionId, {
      id: sessionId,
      idBuf: Buffer.from(sessionId, 'utf8'),
      expiresAt,
    });
    this.sanitizer?.registerSecret(sessionId);

    const maxAgeSec = Math.floor(this.sessionTtlMs / 1000);
    const securePart = secure ? '; Secure' : '';
    const cookieHeader = `${STAGE_SESSION_COOKIE_NAME}=${sessionId}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${maxAgeSec}${securePart}`;
    return { cookieHeader, expiresAt };
  }

  public verifyStageCookie(req: http.IncomingMessage): boolean {
    const cookieHeader = req.headers.cookie;
    if (!cookieHeader) {
      return false;
    }
    const cookies = parseCookies(cookieHeader);
    const candidate = cookies.get(STAGE_SESSION_COOKIE_NAME);
    if (!candidate) {
      return false;
    }
    this.pruneExpiredSessions();
    const record = this.stageSessions.get(candidate);
    if (!record) {
      return false;
    }
    if (record.expiresAt <= Date.now()) {
      this.evictSession(record.id);
      return false;
    }
    if (!this.constantTimeEquals(candidate, record.idBuf)) {
      return false;
    }
    // Refresh LRU position on active use
    this.stageSessions.delete(record.id);
    this.stageSessions.set(record.id, record);
    return true;
  }

  public verifyStageRequest(req: http.IncomingMessage): boolean {
    if (this.verifyRequestBearer(req)) {
      return true;
    }
    return this.verifyStageCookie(req);
  }

  public activeSessionCount(): number {
    this.pruneExpiredSessions();
    return this.stageSessions.size;
  }

  private evictSession(id: string): void {
    this.stageSessions.delete(id);
    this.sanitizer?.unregisterSecret(id);
  }

  private pruneExpiredSessions(): void {
    const now = Date.now();
    for (const [id, record] of this.stageSessions.entries()) {
      if (record.expiresAt <= now) {
        this.evictSession(id);
      }
    }
  }

  private constantTimeEquals(candidate: string, expected: Buffer): boolean {
    const candidateBuf = Buffer.from(candidate, 'utf8');
    if (candidateBuf.length !== expected.length) {
      return false;
    }
    return crypto.timingSafeEqual(candidateBuf, expected);
  }
}

function parseCookies(header: string): Map<string, string> {
  const result = new Map<string, string>();
  for (const part of header.split(';')) {
    const idx = part.indexOf('=');
    if (idx <= 0) {
      continue;
    }
    const name = part.slice(0, idx).trim();
    const value = part.slice(idx + 1).trim();
    if (name.length > 0) {
      result.set(name, value);
    }
  }
  return result;
}
