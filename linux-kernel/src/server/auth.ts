import crypto from 'node:crypto';
import type http from 'node:http';
import type { LogSanitizer } from '../diagnostics/sanitizer.ts';

export const STAGE_SESSION_COOKIE_NAME = 'morphstage_stage_session';
const DEFAULT_SESSION_TTL_MS = 12 * 60 * 60 * 1000; // 12 hours

interface StageSessionRecord {
  id: string;
  expiresAt: number;
}

export class TokenManager {
  private readonly authTokenBuf: Buffer;
  private readonly stageSessions = new Map<string, StageSessionRecord>();
  private readonly sessionTtlMs: number;
  private readonly sanitizer?: LogSanitizer;

  constructor(authToken: string, sanitizer?: LogSanitizer, sessionTtlMs = DEFAULT_SESSION_TTL_MS) {
    if (!authToken || authToken.trim().length < 16) {
      throw new Error('Auth token must be at least 16 characters');
    }
    this.authTokenBuf = Buffer.from(authToken.trim(), 'utf8');
    this.sessionTtlMs = sessionTtlMs;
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

  public issueStageSessionCookie(): { cookieHeader: string; expiresAt: number } {
    this.pruneExpiredSessions();
    const sessionId = crypto.randomBytes(24).toString('hex');
    const expiresAt = Date.now() + this.sessionTtlMs;
    this.stageSessions.set(sessionId, { id: sessionId, expiresAt });
    this.sanitizer?.registerSecret(sessionId);

    const maxAgeSec = Math.floor(this.sessionTtlMs / 1000);
    const cookieHeader = `${STAGE_SESSION_COOKIE_NAME}=${sessionId}; Path=/; HttpOnly; SameSite=Strict; Max-Age=${maxAgeSec}`;
    return { cookieHeader, expiresAt };
  }

  public verifyStageRequest(req: http.IncomingMessage): boolean {
    if (this.verifyRequestBearer(req)) {
      return true;
    }
    const cookieHeader = req.headers.cookie;
    if (!cookieHeader) {
      return false;
    }
    const cookies = parseCookies(cookieHeader);
    const candidate = cookies.get(STAGE_SESSION_COOKIE_NAME);
    if (!candidate) {
      return false;
    }
    const now = Date.now();
    for (const record of this.stageSessions.values()) {
      if (record.expiresAt <= now) {
        this.stageSessions.delete(record.id);
        continue;
      }
      if (this.constantTimeEquals(candidate, Buffer.from(record.id, 'utf8'))) {
        return true;
      }
    }
    return false;
  }

  private pruneExpiredSessions(): void {
    const now = Date.now();
    for (const [id, record] of this.stageSessions.entries()) {
      if (record.expiresAt <= now) {
        this.stageSessions.delete(id);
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
