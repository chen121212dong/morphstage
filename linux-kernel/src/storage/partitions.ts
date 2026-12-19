import fs from 'node:fs';
import path from 'node:path';
import type { PartitionPaths } from '../protocol/types.ts';

const SENSITIVE_HOME_DIR_SEGMENTS = new Set([
  '.ssh',
  '.gnupg',
  '.aws',
  '.config',
  '.claude',
  '.codex',
  '.dsh',
  '.npm',
  '.netrc',
  'oauth',
  'credentials',
  'tokens',
]);

export interface RootfsSwapResult {
  activatedPath: string;
  backupPath: string | null;
  preservedData: boolean;
  preservedHomeUser: boolean;
}

export class StoragePartitionManager {
  public readonly paths: PartitionPaths;

  constructor(paths: PartitionPaths) {
    this.paths = {
      rootfsBase: path.resolve(paths.rootfsBase),
      workspace: path.resolve(paths.workspace),
      plugins: path.resolve(paths.plugins),
      shell: path.resolve(paths.shell),
      data: path.resolve(paths.data),
      homeUser: path.resolve(paths.homeUser),
      diagnostics: path.resolve(paths.diagnostics),
    };
    this.assertPhysicalSeparation();
  }

  public ensureAllDirectories(): void {
    fs.mkdirSync(this.paths.rootfsBase, { recursive: true });
    fs.mkdirSync(this.paths.workspace, { recursive: true });
    fs.mkdirSync(this.paths.plugins, { recursive: true });
    fs.mkdirSync(this.paths.shell, { recursive: true });
    fs.mkdirSync(this.paths.data, { recursive: true });
    fs.mkdirSync(this.paths.homeUser, { recursive: true });
    fs.mkdirSync(this.paths.diagnostics, { recursive: true });
  }

  /**
   * Verifies AC-0-11 physical separation invariant:
   * - `/data/` and `/home/user/` must NEVER reside inside `/workspace/` (Git-managed)
   *   or inside `rootfs-base` (replaceable OS layer).
   * - `/workspace/plugins/` and `/workspace/shell/` must reside inside `/workspace/`.
   */
  public assertPhysicalSeparation(): void {
    if (!isWithinOrEqual(this.paths.plugins, this.paths.workspace)) {
      throw new Error(`plugins dir (${this.paths.plugins}) must be inside workspace (${this.paths.workspace})`);
    }
    if (!isWithinOrEqual(this.paths.shell, this.paths.workspace)) {
      throw new Error(`shell dir (${this.paths.shell}) must be inside workspace (${this.paths.workspace})`);
    }

    const protectedDirs = [
      ['data', this.paths.data],
      ['homeUser', this.paths.homeUser],
    ] as const;

    const volatileDirs = [
      ['workspace', this.paths.workspace],
      ['rootfsBase', this.paths.rootfsBase],
    ] as const;

    for (const [protName, protPath] of protectedDirs) {
      for (const [volName, volPath] of volatileDirs) {
        if (isWithinOrEqual(protPath, volPath) || isWithinOrEqual(volPath, protPath)) {
          throw new Error(
            `Partition isolation violation: ${protName} (${protPath}) overlaps ${volName} (${volPath})`
          );
        }
      }
    }
  }

  /**
   * Atomically replaces `rootfs-base` with a verified staged directory while preserving
   * `/home/user/` and `/data/` intact (AC-0-02 / AC-0-11).
   */
  public replaceRootfsBase(stagedDir: string): RootfsSwapResult {
    const resolvedStaged = path.resolve(stagedDir);
    if (!fs.existsSync(resolvedStaged) || !fs.statSync(resolvedStaged).isDirectory()) {
      throw new Error(`Staged rootfs directory does not exist: ${resolvedStaged}`);
    }

    const prevPath = `${this.paths.rootfsBase}.prev`;
    let backupCreated = false;

    try {
      if (fs.existsSync(prevPath)) {
        fs.rmSync(prevPath, { recursive: true, force: true });
      }
      if (fs.existsSync(this.paths.rootfsBase)) {
        moveDirSync(this.paths.rootfsBase, prevPath);
        backupCreated = true;
      }
      moveDirSync(resolvedStaged, this.paths.rootfsBase);
    } catch (err) {
      // Roll back to previous rootfs-base if activation fails
      if (backupCreated && !fs.existsSync(this.paths.rootfsBase) && fs.existsSync(prevPath)) {
        moveDirSync(prevPath, this.paths.rootfsBase);
      }
      throw err;
    }

    return {
      activatedPath: this.paths.rootfsBase,
      backupPath: backupCreated ? prevPath : null,
      preservedData: fs.existsSync(this.paths.data),
      preservedHomeUser: fs.existsSync(this.paths.homeUser),
    };
  }

  /**
   * Checks whether a path inside `/home/user/` belongs to sensitive CLI OAuth/auth
   * directories that MUST be excluded from default backup/diagnostic exports (NFR-06).
   */
  public isSensitiveAuthPath(targetPath: string): boolean {
    const resolved = path.resolve(targetPath);
    if (!isWithinOrEqual(resolved, this.paths.homeUser)) {
      return false;
    }
    const rel = path.relative(this.paths.homeUser, resolved);
    if (!rel) {
      return false;
    }
    const segments = rel.split(path.sep).map((s) => s.toLowerCase());
    return segments.some(
      (seg) =>
        SENSITIVE_HOME_DIR_SEGMENTS.has(seg) ||
        seg.includes('oauth') ||
        seg.includes('credential') ||
        seg.includes('token')
    );
  }
}

function moveDirSync(src: string, dest: string): void {
  try {
    fs.renameSync(src, dest);
  } catch (err) {
    const code = (err as NodeJS.ErrnoException)?.code;
    if (code !== 'EXDEV' && code !== 'EPERM' && code !== 'EBUSY') {
      throw err;
    }
    // Cross-device or Windows handle-contention fallback: copy then remove source
    fs.cpSync(src, dest, { recursive: true, force: true, verbatimSymlinks: true });
    fs.rmSync(src, { recursive: true, force: true });
  }
}

function isWithinOrEqual(child: string, parent: string): boolean {
  const normChild = process.platform === 'win32' ? path.resolve(child).toLowerCase() : path.resolve(child);
  const normParent = process.platform === 'win32' ? path.resolve(parent).toLowerCase() : path.resolve(parent);
  const rel = path.relative(normParent, normChild);
  return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel));
}
