import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import type { GitCommitEntry, GitStatusSummary } from '../protocol/types.ts';
import type { DiagnosticsLogger } from '../diagnostics/logger.ts';
import type { StoragePartitionManager } from './partitions.ts';

const WORKSPACE_GITIGNORE = `# MorphStage Stage 0 Git-managed workspace ignore rules
# Persistent /data/ and /home/user/ live outside /workspace/, and are also ignored here defensively.
data/
home/
.env
.env.*
*.key
*.pem
*secret*
*token*
node_modules/
*.log
.DS_Store
`;

export interface GitCommitResult {
  committed: boolean;
  hash: string | null;
  message: string;
}

export interface GitRollbackResult {
  rolledBack: boolean;
  previousCommit: string | null;
  currentCommit: string | null;
}

export class WorkspaceGitManager {
  private readonly partitions: StoragePartitionManager;
  private readonly logger: DiagnosticsLogger;

  constructor(partitions: StoragePartitionManager, logger: DiagnosticsLogger) {
    this.partitions = partitions;
    this.logger = logger;
  }

  public ensureInitialized(): GitStatusSummary {
    this.partitions.ensureAllDirectories();
    const workspaceDir = this.partitions.paths.workspace;
    const gitDir = path.join(workspaceDir, '.git');

    if (!fs.existsSync(gitDir)) {
      try {
        this.runGit(['init', '-b', 'main']);
      } catch {
        this.runGit(['init']);
        this.runGit(['symbolic-ref', 'HEAD', 'refs/heads/main']);
      }
      this.runGit(['config', 'user.name', 'MorphStage']);
      this.runGit(['config', 'user.email', 'local@morphstage.invalid']);
      this.runGit(['config', 'commit.gpgsign', 'false']);
      this.logger.info('git', 'Initialized workspace Git repository', { workspaceDir });
    } else {
      this.ensureLocalIdentity();
    }

    const gitignorePath = path.join(workspaceDir, '.gitignore');
    if (!fs.existsSync(gitignorePath)) {
      fs.writeFileSync(gitignorePath, WORKSPACE_GITIGNORE, 'utf8');
    }

    const pluginsKeep = path.join(this.partitions.paths.plugins, '.gitkeep');
    if (!fs.existsSync(pluginsKeep)) {
      fs.writeFileSync(pluginsKeep, '', 'utf8');
    }

    const shellKeep = path.join(this.partitions.paths.shell, '.gitkeep');
    if (!fs.existsSync(shellKeep)) {
      fs.writeFileSync(shellKeep, '', 'utf8');
    }

    if (!this.getHeadCommit()) {
      this.runGit(['add', '-A']);
      this.runGit(['commit', '-m', 'chore(workspace): initialize stage 0 managed workspace']);
      this.logger.info('git', 'Created initial workspace commit', {
        headCommit: this.getHeadCommit(),
      });
    }

    return this.getStatus();
  }

  public getStatus(): GitStatusSummary {
    const gitDir = path.join(this.partitions.paths.workspace, '.git');
    if (!fs.existsSync(gitDir)) {
      return {
        initialized: false,
        branch: '',
        headCommit: null,
        clean: true,
        changedFiles: [],
      };
    }

    const branch = this.getBranchName();
    const headCommit = this.getHeadCommit();
    const porcelain = this.runGit(['status', '--porcelain']).trim();
    const changedFiles = porcelain
      ? porcelain
          .split('\n')
          .map((line) => line.trim())
          .filter(Boolean)
      : [];

    return {
      initialized: true,
      branch,
      headCommit,
      clean: changedFiles.length === 0,
      changedFiles,
    };
  }

  public getLog(limit = 20): GitCommitEntry[] {
    const safeLimit = Math.max(1, Math.min(limit, 100));
    if (!this.getHeadCommit()) {
      return [];
    }
    const raw = this.runGit([
      'log',
      `-n`,
      String(safeLimit),
      '--format=%H%x1f%h%x1f%s%x1f%aI',
    ]).trim();

    if (!raw) {
      return [];
    }

    return raw.split('\n').map((line) => {
      const [hash = '', shortHash = '', message = '', timestamp = ''] = line.split('\x1f');
      return { hash, shortHash, message, timestamp };
    });
  }

  /**
   * Auto-commits `/workspace/plugins/` and `/workspace/shell/` prior to edits (AC-0-07).
   * Strictly scoped to `/workspace/`; never stages or modifies `/data/` or `/home/user/`.
   */
  public autoCommit(message?: string): GitCommitResult {
    this.ensureInitialized();
    const commitMsg =
      message && message.trim().length > 0
        ? message.trim().slice(0, 200)
        : `chore(auto-backup): snapshot before workspace change (${new Date().toISOString()})`;

    this.runGit(['add', '-A']);
    const staged = this.runGit(['status', '--porcelain']).trim();
    if (!staged) {
      return {
        committed: false,
        hash: this.getHeadCommit(),
        message: 'Workspace clean; nothing to commit',
      };
    }

    this.runGit(['commit', '-m', commitMsg]);
    const newHash = this.getHeadCommit();
    this.logger.info('git', 'Workspace auto-commit created', {
      hash: newHash,
      message: commitMsg,
    });
    return {
      committed: true,
      hash: newHash,
      message: commitMsg,
    };
  }

  /**
   * One-click Git rollback of `/workspace/` (AC-0-07 / AC-0-08).
   * - If `target` is omitted and working tree has uncommitted changes: resets to `HEAD` and cleans untracked files.
   * - If `target` is omitted and working tree is clean: resets to `HEAD~1` (if parent exists) and cleans untracked files.
   * - If `target` is explicitly provided: validates ref safely and resets to that commit.
   * Strictly NEVER touches `/data/` or `/home/user/`.
   */
  public rollback(target?: string): GitRollbackResult {
    this.ensureInitialized();
    const previousCommit = this.getHeadCommit();
    if (!previousCommit) {
      throw new Error('Cannot rollback: workspace repository has no commits');
    }

    let resolvedRef: string;
    if (target && target.trim().length > 0) {
      const trimmed = target.trim();
      if (trimmed.startsWith('-') || !/^[A-Za-z0-9._~^/-]+$/.test(trimmed)) {
        throw new Error(`Invalid git rollback target: ${trimmed}`);
      }
      resolvedRef = this.runGit(['rev-parse', '--verify', `${trimmed}^{commit}`]).trim();
    } else {
      const status = this.getStatus();
      if (!status.clean) {
        resolvedRef = previousCommit;
      } else {
        const hasParent = this.tryRevParse('HEAD~1^{commit}');
        resolvedRef = hasParent ?? previousCommit;
      }
    }

    this.runGit(['reset', '--hard', resolvedRef]);
    this.runGit(['clean', '-fd']);

    const currentCommit = this.getHeadCommit();
    this.logger.warn('git', 'Executed one-click workspace rollback', {
      previousCommit,
      currentCommit,
    });

    return {
      rolledBack: true,
      previousCommit,
      currentCommit,
    };
  }

  private ensureLocalIdentity(): void {
    try {
      this.runGit(['config', '--local', '--get', 'user.name']);
    } catch {
      this.runGit(['config', 'user.name', 'MorphStage']);
      this.runGit(['config', 'user.email', 'local@morphstage.invalid']);
      this.runGit(['config', 'commit.gpgsign', 'false']);
    }
  }

  private getBranchName(): string {
    try {
      const name = this.runGit(['rev-parse', '--abbrev-ref', 'HEAD']).trim();
      return name || 'main';
    } catch {
      return 'main';
    }
  }

  private getHeadCommit(): string | null {
    return this.tryRevParse('HEAD');
  }

  private tryRevParse(ref: string): string | null {
    try {
      const hash = this.runGit(['rev-parse', '--verify', ref]).trim();
      return hash.length > 0 ? hash : null;
    } catch {
      return null;
    }
  }

  private resolveGitBinary(): string {
    const override = process.env.MORPHSTAGE_GIT_BIN?.trim();
    if (override) {
      return override;
    }
    if (process.platform !== 'win32' && fs.existsSync('/usr/bin/git')) {
      return '/usr/bin/git';
    }
    return 'git';
  }

  private runGit(args: string[]): string {
    const basePath = process.env.PATH ?? '';
    const ensuredPath =
      process.platform === 'win32'
        ? basePath
        : [basePath, '/usr/local/bin', '/usr/bin', '/bin'].filter(Boolean).join(':');

    return execFileSync(
      this.resolveGitBinary(),
      ['-c', `safe.directory=${this.partitions.paths.workspace}`, ...args],
      {
        cwd: this.partitions.paths.workspace,
        encoding: 'utf8',
        stdio: ['ignore', 'pipe', 'pipe'],
        env: {
          ...process.env,
          PATH: ensuredPath,
          GIT_TERMINAL_PROMPT: '0',
        },
      }
    );
  }
}
