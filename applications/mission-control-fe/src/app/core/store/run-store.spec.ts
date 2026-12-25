import '@angular/compiler';
import { describe, expect, it, vi } from 'vitest';
import { flush, liveError, loadedAgentSlices } from '../../testing/store';
import { apiRun } from '../../testing/models';

const REF = { hostId: 'dh-local', containerId: 'c-1', name: 'atlas' };

describe('RunStore', () => {
  it('addresses the agent behind the id', async () => {
    const settings = { effort: null, permissionMode: null, allow: [], deny: [] };
    const runs = {
      list: vi.fn().mockResolvedValue([apiRun('r-1')]), get: vi.fn().mockResolvedValue(apiRun('r-1')),
      start: vi.fn().mockResolvedValue({ runId: 'r-2', status: 'queued' }),
      cancel: vi.fn().mockResolvedValue(apiRun('r-1')),
      settings: vi.fn().mockResolvedValue(settings), saveSettings: vi.fn().mockResolvedValue(settings),
    };
    const { agents, runs: store } = await loadedAgentSlices({ agents: { runs } });
    const id = agents.agents()[0].id;

    expect(await store.list(id)).toHaveLength(1);
    expect((await store.get(id, 'r-1'))!.runId).toBe('r-1');
    expect(await store.start(id, { prompt: 'go' })).toMatchObject({ runId: 'r-2' });
    await store.cancel(id, 'r-1');
    await store.settings(id);
    await store.saveSettings(id, settings);
    expect(runs.start).toHaveBeenCalledWith(REF, { prompt: 'go' });
    expect(runs.cancel).toHaveBeenCalledWith(REF, 'r-1');
    expect(runs.saveSettings).toHaveBeenCalledWith(REF, settings);
  });

  it('says why an action failed, and keeps quiet about a poll that did', async () => {
    const refused = vi.fn().mockRejectedValue(new Error('20 runs are waiting'));
    const { agents, ctx, runs: store } = await loadedAgentSlices({ agents: { runs: { list: refused, start: refused } } });
    const id = agents.agents()[0].id;

    expect(await store.list(id)).toBeNull();
    expect(liveError(ctx)).toBeNull();
    expect(await store.start(id, { prompt: 'go' })).toBeNull();
    expect(liveError(ctx)).toContain('20 runs are waiting');
    expect(await store.list('nobody')).toBeNull();
    expect(await store.start('nobody', { prompt: 'go' })).toBeNull();
    await flush();
  });
});
