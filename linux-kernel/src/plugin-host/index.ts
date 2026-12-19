/**
 * Stage 0 skeleton for plugin-host (Slot Tree & hot-mount contract).
 * Full hot-load / hot-disable / fallback execution is delivered in Stage 1 (WBS 1.1-1.2).
 */

export const CORE_SLOTS = [
  'shell.home',
  'stage.fullscreen',
  'chat.card',
  'shell.drawer',
  'companion.avatar',
  'browser.userscript',
] as const;

export type CoreSlotId = (typeof CORE_SLOTS)[number];

export interface PluginManifest {
  id: string;
  name: string;
  version: string;
  slots: CoreSlotId[];
  permissions: string[];
  entry: string;
}

export interface SlotMountRecord {
  slot: CoreSlotId;
  pluginId: string;
  version: string;
  status: 'mounted' | 'fallback' | 'disabled';
}

export interface PluginHostContract {
  readonly stage: 'stub-stage0';
  listSlots(): readonly CoreSlotId[];
  listMounted(): SlotMountRecord[];
  validateManifest(manifest: unknown): manifest is PluginManifest;
}

const PLUGIN_ID_PATTERN = /^[a-z0-9][a-z0-9._-]{0,63}$/i;

function isSafeRelativeEntry(entry: string): boolean {
  const trimmed = entry.trim();
  if (!trimmed || trimmed.includes('\0') || trimmed.startsWith('/') || trimmed.startsWith('\\')) {
    return false;
  }
  if (/^[a-zA-Z]:/.test(trimmed)) {
    return false;
  }
  const segments = trimmed.split(/[/\\]+/).filter(Boolean);
  return segments.length > 0 && !segments.some((seg) => seg === '..');
}

export class Stage0PluginHostStub implements PluginHostContract {
  public readonly stage = 'stub-stage0' as const;
  private readonly mounted = new Map<CoreSlotId, SlotMountRecord>();

  constructor() {
    this.mounted.set('stage.fullscreen', {
      slot: 'stage.fullscreen',
      pluginId: 'builtin.default-stage',
      version: '0.1.0-stage0',
      status: 'mounted',
    });
  }

  public listSlots(): readonly CoreSlotId[] {
    return CORE_SLOTS;
  }

  public listMounted(): SlotMountRecord[] {
    return Array.from(this.mounted.values());
  }

  public validateManifest(manifest: unknown): manifest is PluginManifest {
    if (!manifest || typeof manifest !== 'object') {
      return false;
    }
    const candidate = manifest as Record<string, unknown>;
    return (
      typeof candidate.id === 'string' &&
      PLUGIN_ID_PATTERN.test(candidate.id) &&
      typeof candidate.name === 'string' &&
      candidate.name.trim().length > 0 &&
      typeof candidate.version === 'string' &&
      candidate.version.trim().length > 0 &&
      typeof candidate.entry === 'string' &&
      isSafeRelativeEntry(candidate.entry) &&
      Array.isArray(candidate.slots) &&
      candidate.slots.length > 0 &&
      candidate.slots.every((slot) => typeof slot === 'string' && (CORE_SLOTS as readonly string[]).includes(slot)) &&
      Array.isArray(candidate.permissions) &&
      candidate.permissions.every((perm) => typeof perm === 'string' && perm.trim().length > 0)
    );
  }
}
