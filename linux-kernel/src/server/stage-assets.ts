import fs from 'node:fs';
import path from 'node:path';

export interface ResolvedStageAsset {
  filePath: string;
  contentType: string;
  source: 'workspace-shell' | 'builtin-default-stage';
}

const MIME_TYPES: Record<string, string> = {
  '.html': 'text/html; charset=utf-8',
  '.htm': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
  '.cjs': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.map': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.wasm': 'application/wasm',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
  '.otf': 'font/otf',
  '.mp3': 'audio/mpeg',
  '.ogg': 'audio/ogg',
  '.wav': 'audio/wav',
  '.mp4': 'video/mp4',
  '.webm': 'video/webm',
  '.glb': 'model/gltf-binary',
  '.gltf': 'model/gltf+json',
  '.bin': 'application/octet-stream',
  '.txt': 'text/plain; charset=utf-8',
};

export class StageAssetResolver {
  private readonly workspaceShellDir: string;
  private readonly builtinStageDir: string;

  constructor(workspaceShellDir: string, builtinStageDir: string) {
    this.workspaceShellDir = path.resolve(workspaceShellDir);
    this.builtinStageDir = path.resolve(builtinStageDir);
  }

  /**
   * Resolves a `/stage/...` request path safely against workspace/shell first,
   * then falls back to plugins-builtin/default-stage.
   * Returns `'FORBIDDEN'` on path traversal attempts, or `null` if not found.
   */
  public resolve(requestPathname: string): ResolvedStageAsset | 'FORBIDDEN' | null {
    let rawRelative = requestPathname.replace(/^\/stage\/?/, '');
    try {
      rawRelative = decodeURIComponent(rawRelative);
    } catch {
      return 'FORBIDDEN';
    }

    if (rawRelative.includes('\0')) {
      return 'FORBIDDEN';
    }

    // Reject explicit path traversal attempts before path normalization
    const segments = rawRelative.split(/[/\\]+/).filter(Boolean);
    if (segments.some((seg) => seg === '..')) {
      return 'FORBIDDEN';
    }

    const relativeTarget = segments.length === 0 ? 'index.html' : segments.join(path.sep);

    const fromWorkspace = this.tryResolveInBase(this.workspaceShellDir, relativeTarget);
    if (fromWorkspace === 'FORBIDDEN') {
      return 'FORBIDDEN';
    }
    if (fromWorkspace) {
      return {
        filePath: fromWorkspace,
        contentType: getContentType(fromWorkspace),
        source: 'workspace-shell',
      };
    }

    const fromBuiltin = this.tryResolveInBase(this.builtinStageDir, relativeTarget);
    if (fromBuiltin === 'FORBIDDEN') {
      return 'FORBIDDEN';
    }
    if (fromBuiltin) {
      return {
        filePath: fromBuiltin,
        contentType: getContentType(fromBuiltin),
        source: 'builtin-default-stage',
      };
    }

    return null;
  }

  private tryResolveInBase(baseDir: string, relativeTarget: string): string | 'FORBIDDEN' | null {
    const candidate = path.resolve(baseDir, relativeTarget);
    const relCheck = path.relative(baseDir, candidate);
    if (relCheck.startsWith('..') || path.isAbsolute(relCheck)) {
      return 'FORBIDDEN';
    }

    if (!fs.existsSync(candidate)) {
      return null;
    }

    let targetFile = candidate;
    let stat: fs.Stats;
    try {
      stat = fs.statSync(candidate);
    } catch {
      return null;
    }

    if (stat.isDirectory()) {
      const indexCandidate = path.join(candidate, 'index.html');
      if (!fs.existsSync(indexCandidate)) {
        return null;
      }
      try {
        if (!fs.statSync(indexCandidate).isFile()) {
          return null;
        }
      } catch {
        return null;
      }
      targetFile = indexCandidate;
    } else if (!stat.isFile()) {
      return null;
    }

    // Guard ALL resolved file paths (including directory index.html) against symlinks escaping baseDir
    try {
      const realBase = fs.realpathSync(baseDir);
      const realFile = fs.realpathSync(targetFile);
      const realRel = path.relative(realBase, realFile);
      if (realRel.startsWith('..') || path.isAbsolute(realRel)) {
        return 'FORBIDDEN';
      }
      return realFile;
    } catch {
      return null;
    }
  }
}

function getContentType(filePath: string): string {
  const ext = path.extname(filePath).toLowerCase();
  return MIME_TYPES[ext] ?? 'application/octet-stream';
}
