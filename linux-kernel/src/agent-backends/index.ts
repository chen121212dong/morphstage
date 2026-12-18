/**
 * Stage 0 skeleton for agent-backends (ACP + mainstream CLI + Handoff contract).
 * Clean-room independent interface; strictly no AGPL source code copied.
 */

export type AgentBackendKind = 'acp' | 'claude-code' | 'codex-cli' | 'dsh-cli';

export type UnifiedCardType = 'text' | 'tool_call' | 'diff' | 'approval';

export interface UnifiedAgentCard {
  id: string;
  sessionId: string;
  backend: AgentBackendKind;
  cardType: UnifiedCardType;
  timestamp: number;
  data: Record<string, unknown>;
}

export interface HandoffContext {
  sessionId: string;
  goal: string;
  gitDiff: string;
  recentTerminalOutput: string;
  targetBackend: AgentBackendKind;
}

export interface AgentBackendsContract {
  readonly stage: 'stub-stage0';
  supportedBackends(): readonly AgentBackendKind[];
}

export class Stage0AgentBackendsStub implements AgentBackendsContract {
  public readonly stage = 'stub-stage0' as const;

  public supportedBackends(): readonly AgentBackendKind[] {
    return ['acp', 'claude-code', 'codex-cli', 'dsh-cli'] as const;
  }
}
