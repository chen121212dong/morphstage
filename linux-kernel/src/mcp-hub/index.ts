/**
 * Stage 0 skeleton for mcp-hub (local MCP server manager & stage-scoped authorization).
 * Enforces stage isolation contract: isolated-browser MUST NOT access MCP tools.
 */

export type StageScope = 'main-stage' | 'isolated-browser';

export interface McpServerSpec {
  id: string;
  command: 'npx' | 'uvx' | 'node' | 'python3';
  args: string[];
  allowedStages: StageScope[];
}

export interface McpHubContract {
  readonly stage: 'stub-stage0';
  isStageAuthorized(scope: StageScope): boolean;
  listServers(): McpServerSpec[];
}

export class Stage0McpHubStub implements McpHubContract {
  public readonly stage = 'stub-stage0' as const;

  public isStageAuthorized(scope: StageScope): boolean {
    // Hard boundary from docs/02-架构/04-接口与鉴权.md: isolated browser is physically forbidden.
    return scope === 'main-stage';
  }

  public listServers(): McpServerSpec[] {
    return [];
  }
}
