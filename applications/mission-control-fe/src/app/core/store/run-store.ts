import { inject, Injectable } from '@angular/core';
import { AgentRef, ApiRun, ApiRunRequest, ApiRunSettings } from '../hermes-api';
import { AgentStore } from './agent-store';
import { StoreContext } from './store-context';

/** Whether a run still has something to do. */
export const inFlight = (run: ApiRun): boolean => run.status === 'queued' || run.status === 'running';

/**
 * An agent's headless runs and what they may do. The container keeps both and only the Runs tab
 * reads them, so nothing is held here: every call answers with what it found, or null once the
 * failure is on screen.
 */
@Injectable({ providedIn: 'root' })
export class RunStore {
  private readonly ctx = inject(StoreContext);
  private readonly agents = inject(AgentStore);

  /** Quiet on failure, like every background read: the next poll is the retry. */
  async list(agentId: string): Promise<ApiRun[] | null> {
    const resolved = this.agents.resolve(agentId);
    return resolved ? this.ctx.api.agents.runs.list(resolved.ref).catch(() => null) : null;
  }

  get(agentId: string, runId: string): Promise<ApiRun | null> {
    return this.ask(agentId, 'run load', ref => this.ctx.api.agents.runs.get(ref, runId));
  }

  start(agentId: string, request: ApiRunRequest): Promise<{ runId: string } | null> {
    return this.ask(agentId, 'run', ref => this.ctx.api.agents.runs.start(ref, request));
  }

  cancel(agentId: string, runId: string): Promise<ApiRun | null> {
    return this.ask(agentId, 'cancel run', ref => this.ctx.api.agents.runs.cancel(ref, runId));
  }

  settings(agentId: string): Promise<ApiRunSettings | null> {
    return this.ask(agentId, 'run settings load', ref => this.ctx.api.agents.runs.settings(ref));
  }

  saveSettings(agentId: string, settings: ApiRunSettings): Promise<ApiRunSettings | null> {
    return this.ask(agentId, 'run settings save',
      ref => this.ctx.api.agents.runs.saveSettings(ref, settings));
  }

  private async ask<T>(
    agentId: string, label: string, call: (ref: AgentRef) => Promise<T>,
  ): Promise<T | null> {
    const resolved = this.agents.resolve(agentId);
    if (!resolved) { this.ctx.gone('profile'); return null; }
    try {
      return await call(resolved.ref);
    } catch (e) {
      this.ctx.toastFailure(label, e);
      return null;
    }
  }
}
