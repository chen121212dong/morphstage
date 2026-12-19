/**
 * LogSanitizer: strips secrets, auth tokens, API keys, passwords, and OTPs
 * before any log entry is persisted or exported (AC-0-10 / NFR-05 / NFR-06).
 */

const REDACTED = '[REDACTED]';

const SENSITIVE_KEY_PATTERN =
  /^(authorization|x-api-key|cookie|set-cookie|token|auth_?token|access_?token|refresh_?token|session_?id|api_?key|secret|password|passwd|pwd|otp|verification_?code|captcha|credential|private_?key)$|(?:^|_|-)(?:api_?key|auth_?token|access_?token|refresh_?token|secret|password|private_?key|token)$|(?:ApiKey|AuthToken|AccessToken|RefreshToken|PrivateKey|Secret|Token)$/i;

const SECRET_VALUE_PATTERNS: Array<[RegExp, string]> = [
  [/Bearer\s+[A-Za-z0-9._~+/-]+=*/gi, `Bearer ${REDACTED}`],
  [/\bsk-[A-Za-z0-9_-]{12,}\b/g, REDACTED],
  [/\bgh[pousr]_[A-Za-z0-9]{20,}\b/g, REDACTED],
  [/\bAIza[0-9A-Za-z_-]{20,}\b/g, REDACTED],
  [/\bAKIA[0-9A-Z]{16}\b/g, REDACTED],
  [/\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b/g, REDACTED],
  [/(morphstage_stage_session=)[^;\s]+/gi, `$1${REDACTED}`],
  [/((?:x-api-key|password|passwd|pwd|api[_-]?key|auth[_-]?token|access[_-]?token|refresh[_-]?token|secret|otp|验证码|密码)\s*[:=]\s*["']?)[^\s"',;}{]+/gi, `$1${REDACTED}`],
];

export class LogSanitizer {
  private readonly runtimeSecrets = new Set<string>();

  public registerSecret(secret: string | undefined): void {
    if (secret && secret.length >= 8) {
      this.runtimeSecrets.add(secret);
    }
  }

  public unregisterSecret(secret: string | undefined): void {
    if (secret) {
      this.runtimeSecrets.delete(secret);
    }
  }

  public sanitizeString(input: string): string {
    let output = input;
    for (const secret of this.runtimeSecrets) {
      if (output.includes(secret)) {
        output = output.split(secret).join(REDACTED);
      }
    }
    for (const [pattern, replacement] of SECRET_VALUE_PATTERNS) {
      output = output.replace(pattern, replacement);
    }
    return output;
  }

  public sanitizeValue(value: unknown, depth = 0): unknown {
    if (depth > 8) {
      return '[TRUNCATED]';
    }
    if (typeof value === 'string') {
      return this.sanitizeString(value);
    }
    if (value === null || value === undefined || typeof value === 'number' || typeof value === 'boolean') {
      return value;
    }
    if (Array.isArray(value)) {
      return value.map((item) => this.sanitizeValue(item, depth + 1));
    }
    if (typeof value === 'object') {
      const sanitized: Record<string, unknown> = {};
      for (const [key, val] of Object.entries(value as Record<string, unknown>)) {
        if (SENSITIVE_KEY_PATTERN.test(key)) {
          sanitized[key] = REDACTED;
        } else {
          sanitized[key] = this.sanitizeValue(val, depth + 1);
        }
      }
      return sanitized;
    }
    return String(value);
  }
}
