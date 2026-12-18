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
      candidate.id.length > 0 &&
      typeof candidate.name === 'string' &&
      typeof candidate.version === 'string' &&
      typeof candidate.entry === 'string' &&
      Array.isArray(candidate.slots) &&
      candidate.slots.every((slot) => typeof slot === 'string' && (CORE_SLOTS as readonly string[]).includes(slot)) &&
      Array.isArray(candidate.permissions)
    );
  }
}
