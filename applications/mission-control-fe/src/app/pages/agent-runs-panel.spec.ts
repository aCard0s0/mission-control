import '@angular/compiler';
import { TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiRun } from '../core/hermes-api';
import { AgentRunsPanel } from './agent-runs-panel';
import { choose, el, fill, press, settle, text } from '../testing/dom';
import { agent, apiRun } from '../testing/models';
import { provideStores } from '../testing/store';

const storeStub = (runs: ApiRun[] = []) => ({
  runs: {
    list: vi.fn().mockResolvedValue(runs),
    get: vi.fn(async (_agent: string, id: string) => runs.find(r => r.runId === id) ?? null),
    start: vi.fn().mockResolvedValue({ runId: 'r-9' }),
    cancel: vi.fn().mockResolvedValue(apiRun('r-1', { status: 'cancelled' })),
    settings: vi.fn().mockResolvedValue({ effort: 'high', permissionMode: null, allow: ['Read'], deny: [] }),
    saveSettings: vi.fn(async (_agent: string, wanted: unknown) => wanted),
  },
});

const render = async (store: ReturnType<typeof storeStub>, patch = {}) => {
  TestBed.resetTestingModule();
  TestBed.configureTestingModule({ providers: [...provideStores(store)] });
  const fixture = TestBed.createComponent(AgentRunsPanel);
  fixture.componentRef.setInput('agent', agent('a-1', patch));
  await settle(fixture);
  return fixture;
};

describe('AgentRunsPanel', () => {
  beforeEach(() => { vi.useFakeTimers(); });
  afterEach(() => { vi.clearAllTimers(); vi.useRealTimers(); });

  it('shows what a run wanted and was denied, beside its result', async () => {
    const fixture = await render(storeStub([apiRun('r-1', {
      prompt: 'tidy the board', result: 'All tidy.', sessionId: 's-1', turns: 3,
      denials: [{ tool: 'Bash', input: '{"command":"rm x"}' }],
    })]));
    expect(text(fixture)).toContain('1 denied');
    expect(text(fixture)).not.toContain('All tidy.');

    press(fixture, 'tidy the board');
    await settle(fixture);
    expect(text(fixture)).toContain('All tidy.');
    expect(text(fixture)).toContain('Bash {"command":"rm x"}');
    expect(text(fixture)).toContain('session s-1');

    press(fixture, 'tidy the board');
    await settle(fixture);
    expect(text(fixture)).not.toContain('All tidy.');
  });

  it('starts a run with the prompt, and keeps the prompt when it was refused', async () => {
    const store = storeStub();
    const fixture = await render(store);
    expect(text(fixture)).toContain('No runs yet.');

    store.runs.start.mockResolvedValueOnce(null);
    await fill(fixture, 'prompt', ' go ');
    press(fixture, 'run', '.start');
    await settle(fixture);
    expect(store.runs.start).toHaveBeenCalledWith('a-1', { prompt: 'go' });
    expect(el(fixture).querySelector('textarea')!.value).toBe(' go ');

    press(fixture, 'run', '.start');
    await settle(fixture);
    expect(el(fixture).querySelector('textarea')!.value).toBe('');
  });

  it('follows an open run until it has ended, and lets one in flight be cancelled', async () => {
    const run = apiRun('r-1', { status: 'running', endedAt: null, result: null });
    const store = storeStub([run]);
    const fixture = await render(store);
    press(fixture, run.prompt);
    press(fixture, 'cancel');
    await settle(fixture);
    expect(store.runs.cancel).toHaveBeenCalledWith('a-1', 'r-1');

    const ended = apiRun('r-1', { result: 'done' });
    store.runs.list.mockResolvedValue([ended]);
    store.runs.get.mockResolvedValue(ended);
    await settle(fixture, 5_000);
    expect(text(fixture)).toContain('done');
    expect(text(fixture)).not.toContain('cancel');

    const reads = store.runs.get.mock.calls.length;
    await settle(fixture, 10_000);
    expect(store.runs.get.mock.calls.length).toBe(reads);
  });

  it('saves the rules one a line, and an emptied setting as cleared', async () => {
    const store = storeStub();
    const fixture = await render(store);
    await choose(fixture, 'effort', '');
    await choose(fixture, 'permission mode', 'plan');
    await fill(fixture, 'allow', 'Read\n\n Bash(git log *) ');
    press(fixture, 'save');
    await settle(fixture);

    expect(store.runs.saveSettings).toHaveBeenCalledWith('a-1', {
      effort: '', permissionMode: 'plan', allow: ['Read', 'Bash(git log *)'], deny: [],
    });
    expect(text(fixture)).toContain('saved ✓');
  });

  it('will not save settings it could not read, and says when the agent is signed out', async () => {
    const store = storeStub();
    store.runs.settings.mockResolvedValue(null);
    const fixture = await render(store, { auth: { signedIn: false, method: null, plan: null } });

    expect(Array.from(el(fixture).querySelectorAll('button'))
      .find(b => b.textContent!.trim() === 'save')!.disabled).toBe(true);
    expect(text(fixture)).toContain('this agent is signed out');
  });
});
