import { execFile } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { promisify } from 'node:util';
import type { GitCommitEntry, GitStatusSummary } from '../protocol/types.ts';
import type { DiagnosticsLogger } from '../diagnostics/logger.ts';
import type { StoragePartitionManager } from './partitions.ts';

const execFileAsync = promisify(execFile);
const GIT_TIMEOUT_MS = 20_000;
const GIT_MAX_BUFFER_BYTES = 4 * 1024 * 1024;

const WORKSPACE_GITIGNORE = `# MorphStage Stage 0 Git-managed workspace ignore rules
# Persistent /data/ and /home/user/ live outside /workspace/, and are also ignored here defensively.
data/
home/
.env
.env.*
*.key
*.pem
*.secret
*.token
secrets.*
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
  private opQueue: Promise<unknown> = Promise.resolve();

  constructor(partitions: StoragePartitionManager, logger: DiagnosticsLogger) {
    this.partitions = partitions;
    this.logger = logger;
  }

  public async ensureInitialized(): Promise<GitStatusSummary> {
    return this.enqueue(() => this.ensureInitializedUnlocked());
  }

  public async getStatus(): Promise<GitStatusSummary> {
    return this.enqueue(() => this.getStatusUnlocked());
  }

  public async getLog(limit = 20): Promise<GitCommitEntry[]> {
    return this.enqueue(async () => {
      const safeLimit = Math.max(1, Math.min(limit, 100));
      if (!(await this.getHeadCommit())) {
        return [];
      }
      const raw = (
        await this.runGit([
          'log',
          '-n',
          String(safeLimit),
          '--format=%H%x1f%h%x1f%s%x1f%aI',
        ])
      ).trim();

      if (!raw) {
        return [];
      }

      return raw.split('\n').map((line) => {
        const [hash = '', shortHash = '', message = '', timestamp = ''] = line.split('\x1f');
        return { hash, shortHash, message, timestamp };
      });
    });
  }

  /**
   * Auto-commits `/workspace/plugins/` and `/workspace/shell/` prior to edits (AC-0-07).
   * Strictly scoped to `/workspace/`; never stages or modifies `/data/` or `/home/user/`.
   */
  public async autoCommit(message?: string): Promise<GitCommitResult> {
    return this.enqueue(async () => {
      await this.ensureInitializedUnlocked();
      const commitMsg =
        message && message.trim().length > 0
          ? message.trim().slice(0, 200)
          : `chore(auto-backup): snapshot before workspace change (${new Date().toISOString()})`;

      await this.runGit(['add', '-A', '--', 'plugins', 'shell', '.gitignore']);
      const staged = (await this.runGit(['diff', '--cached', '--name-only'])).trim();
      if (!staged) {
        return {
          committed: false,
          hash: await this.getHeadCommit(),
          message: 'Workspace clean; nothing to commit',
        };
      }

      await this.runGit(['commit', '-m', commitMsg]);
      const newHash = await this.getHeadCommit();
      this.logger.info('git', 'Workspace auto-commit created', {
        hash: newHash,
        message: commitMsg,
      });
      return {
        committed: true,
        hash: newHash,
        message: commitMsg,
      };
    });
  }

  /**
   * One-click Git rollback of `/workspace/` (AC-0-07 / AC-0-08).
   * - If `target` is omitted and working tree has uncommitted changes: resets to `HEAD` and cleans untracked files.
   * - If `target` is omitted and working tree is clean: resets to `HEAD~1` (if parent exists) and cleans untracked files.
   * - If `target` is explicitly provided: validates ref safely and resets to that commit.
   * Strictly NEVER touches `/data/` or `/home/user/`.
   */
  public async rollback(target?: string): Promise<GitRollbackResult> {
    return this.enqueue(async () => {
      await this.ensureInitializedUnlocked();
      const previousCommit = await this.getHeadCommit();
      if (!previousCommit) {
        throw new Error('Cannot rollback: workspace repository has no commits');
      }

      let resolvedRef: string;
      if (target && target.trim().length > 0) {
        const trimmed = target.trim();
        if (trimmed.startsWith('-') || !/^[A-Za-z0-9._~^/-]+$/.test(trimmed)) {
          throw new Error(`Invalid git rollback target: ${trimmed}`);
        }
        resolvedRef = (await this.runGit(['rev-parse', '--verify', `${trimmed}^{commit}`])).trim();
      } else {
        const status = await this.getStatusUnlocked();
        if (!status.clean) {
          resolvedRef = previousCommit;
        } else {
          const hasParent = await this.tryRevParse('HEAD~1^{commit}');
          resolvedRef = hasParent ?? previousCommit;
        }
      }

      await this.runGit(['reset', '--hard', resolvedRef]);
      await this.runGit(['clean', '-fd', '--', 'plugins', 'shell']);

      const currentCommit = await this.getHeadCommit();
      this.logger.warn('git', 'Executed one-click workspace rollback', {
        previousCommit,
        currentCommit,
      });

      return {
        rolledBack: true,
        previousCommit,
        currentCommit,
      };
    });
  }

  private enqueue<T>(task: () => Promise<T>): Promise<T> {
    const run = this.opQueue.then(task, task);
    this.opQueue = run.then(
      () => undefined,
      () => undefined
    );
    return run;
  }

  private async ensureInitializedUnlocked(): Promise<GitStatusSummary> {
    this.partitions.ensureAllDirectories();
    const workspaceDir = this.partitions.paths.workspace;
    const gitDir = path.join(workspaceDir, '.git');

    if (!fs.existsSync(gitDir)) {
      try {
        await this.runGit(['init', '-b', 'main']);
      } catch {
        await this.runGit(['init']);
        await this.runGit(['symbolic-ref', 'HEAD', 'refs/heads/main']);
      }
      await this.runGit(['config', 'user.name', 'MorphStage']);
      await this.runGit(['config', 'user.email', 'local@morphstage.invalid']);
      await this.runGit(['config', 'commit.gpgsign', 'false']);
      this.logger.info('git', 'Initialized workspace Git repository', { workspaceDir });
    } else {
      await this.ensureLocalIdentity();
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

    if (!(await this.getHeadCommit())) {
      await this.runGit(['add', '-A', '--', 'plugins', 'shell', '.gitignore']);
      await this.runGit(['commit', '-m', 'chore(workspace): initialize stage 0 managed workspace']);
      this.logger.info('git', 'Created initial workspace commit', {
        headCommit: await this.getHeadCommit(),
      });
    }

    return this.getStatusUnlocked();
  }

  private async getStatusUnlocked(): Promise<GitStatusSummary> {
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

    const branch = await this.getBranchName();
    const headCommit = await this.getHeadCommit();
    // Preserve leading column whitespace in `git status --porcelain` (XY PATH format)
    const porcelain = await this.runGit(['status', '--porcelain']);
    const rawLines = porcelain
      .split(/\r?\n/)
      .filter((line) => line.length >= 4);

    const changedFiles = rawLines.map((line) => {
      const statusCols = line.slice(0, 2);
      const filePath = line.slice(3);
      return `${statusCols} ${filePath}`;
    });

    const managedDirty = rawLines.some((line) => {
      const rawPath = line.slice(3);
      const target = (rawPath.includes(' -> ') ? rawPath.split(' -> ').pop() ?? rawPath : rawPath).replace(/^"|"$/g, '');
      return target === '.gitignore' || target.startsWith('plugins/') || target.startsWith('shell/');
    });

    return {
      initialized: true,
      branch,
      headCommit,
      clean: !managedDirty,
      changedFiles,
    };
  }

  private async ensureLocalIdentity(): Promise<void> {
    try {
      await this.runGit(['config', '--local', '--get', 'user.name']);
    } catch {
      await this.runGit(['config', 'user.name', 'MorphStage']);
      await this.runGit(['config', 'user.email', 'local@morphstage.invalid']);
      await this.runGit(['config', 'commit.gpgsign', 'false']);
    }
  }

  private async getBranchName(): Promise<string> {
    try {
      const name = (await this.runGit(['rev-parse', '--abbrev-ref', 'HEAD'])).trim();
      return name || 'main';
    } catch {
      return 'main';
    }
  }

  private async getHeadCommit(): Promise<string | null> {
    return this.tryRevParse('HEAD');
  }

  private async tryRevParse(ref: string): Promise<string | null> {
    try {
      const hash = (await this.runGit(['rev-parse', '--verify', ref])).trim();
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

  private async runGit(args: string[]): Promise<string> {
    const basePath = process.env.PATH ?? '';
    const ensuredPath =
      process.platform === 'win32'
        ? basePath
        : [basePath, '/usr/local/bin', '/usr/bin', '/bin'].filter(Boolean).join(':');

    const { stdout } = await execFileAsync(
      this.resolveGitBinary(),
      ['-c', 'core.quotepath=false', '-c', `safe.directory=${this.partitions.paths.workspace}`, ...args],
      {
        cwd: this.partitions.paths.workspace,
        encoding: 'utf8',
        timeout: GIT_TIMEOUT_MS,
        maxBuffer: GIT_MAX_BUFFER_BYTES,
        env: {
          ...process.env,
          PATH: ensuredPath,
          GIT_TERMINAL_PROMPT: '0',
        },
      }
    );
    return stdout;
  }
}
