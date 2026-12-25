import { ApiRun, ApiRunRequest, ApiRunSettings } from './api-types';
import { AgentRef, agentPath } from './agent-ref';
import { ApiHttp, seg } from './http';

/** `/api/agents/**\/runs` — prompts an agent works on without a terminal, and what they may do. */
export class AgentRunsApi {
  constructor(private readonly http: ApiHttp) {}

  /** Newest first, without results and without what each denied tool was asked. */
  list(ref: AgentRef): Promise<ApiRun[]> {
    return this.http.get(`${agentPath(ref)}/runs`);
  }

  get(ref: AgentRef, runId: string): Promise<ApiRun> {
    return this.http.get(`${agentPath(ref)}/runs/${seg(runId)}`);
  }

  start(ref: AgentRef, request: ApiRunRequest): Promise<{ runId: string; status: string }> {
    return this.http.post(`${agentPath(ref)}/runs`, request);
  }

  cancel(ref: AgentRef, runId: string): Promise<ApiRun> {
    return this.http.post(`${agentPath(ref)}/runs/${seg(runId)}/cancel`);
  }

  settings(ref: AgentRef): Promise<ApiRunSettings> {
    return this.http.get(`${agentPath(ref)}/run-settings`);
  }

  saveSettings(ref: AgentRef, settings: ApiRunSettings): Promise<ApiRunSettings> {
    return this.http.put(`${agentPath(ref)}/run-settings`, settings);
  }
}
