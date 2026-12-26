import '@angular/compiler';
import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { AgentProfile, HermesContainer } from '../core/models';
import { AgentsPage } from './agents';
import { el, press, settle } from '../testing/dom';
import { agent, container as buildContainer } from '../testing/models';
import { provideStores } from '../testing/store';

const container: HermesContainer = buildContainer('c-1', { name: 'hermes-prod' });

/** Only what the roster and its create dialog reach for on the store. */
const storeStub = (agents: AgentProfile[]) => ({
  agents: {
    forSelectedContainer: signal(agents),
    byId: (id: string) => agents.find(a => a.id === id) ?? null,
    create: vi.fn().mockResolvedValue('a-new'),
  },
  containers: {
    containers: signal([container]),
    selected: signal(container),
  },
  terminal: { open: vi.fn(), openAgentShell: vi.fn() },
  // the create dialog, rendered as a child
  templates: { templates: signal([]), byId: () => null },
  providers: {
    llmProviders: signal([]),
    endpoints: signal([]),
    modelCatalog: vi.fn().mockResolvedValue({ models: [], source: 'catalog' }),
    modelCatalogLive: vi.fn().mockResolvedValue({ models: [], source: 'live' }),
    models: vi.fn().mockResolvedValue([]),
  },
  setup: { authProviders: vi.fn().mockResolvedValue([]) },
});

const render = (store: ReturnType<typeof storeStub>) => {
  TestBed.resetTestingModule();
  TestBed.configureTestingModule({
    providers: [
      provideRouter([]),
      ...provideStores(store),
    ],
  });
  const fixture = TestBed.createComponent(AgentsPage);
  fixture.detectChanges();
  return { fixture, store };
};

describe('AgentsPage roster', () => {
  beforeEach(() => vi.useFakeTimers());

  afterEach(() => {
    vi.clearAllTimers();
    vi.useRealTimers();
  });

  it('shows one card per profile, with the day\'s totals across them', () => {
    const { fixture } = render(storeStub([
      agent('atlas', { state: 'active', msgsToday: 12, tokensToday: 30 }),
      agent('scribe', { msgsToday: 8, tokensToday: 5 }),
    ]));

    expect(el(fixture).querySelectorAll('.card-wrap').length).toBe(2);
    expect(el(fixture).textContent).toContain('atlas');
    const head = el(fixture).querySelector('.head-stats')!.textContent ?? '';
    expect(head).toContain('active');
    expect(head).toContain('msgs today');
  });

  it('says so when the container holds no profiles', () => {
    const { fixture } = render(storeStub([]));

    expect(el(fixture).textContent).toContain('No profiles in this container');
    expect(el(fixture).querySelectorAll('.card-wrap').length).toBe(0);
  });

  it('names the Hermes commands only for a Hermes container', () => {
    const { fixture, store } = render(storeStub([]));
    expect(el(fixture).textContent).toContain('hermes profile create');

    store.containers.selected.set({ ...container, framework: 'claude-code' });
    fixture.detectChanges();
    expect(el(fixture).textContent).not.toContain('hermes profile');
  });

  it('opens a shell on the agent\'s own session, in the container it runs in', () => {
    const a = agent('atlas');
    const { fixture, store } = render(storeStub([a]));

    el(fixture).querySelector<HTMLButtonElement>('.shell-btn')!.click();

    // what such a request looks like is the store's business — see its own spec
    expect(store.terminal.openAgentShell).toHaveBeenCalledWith(a, container);
  });

  it('lists only the integrations that are up or degraded', () => {
    const { fixture } = render(storeStub([agent('atlas', {
      integrations: [
        { kind: 'slack', status: 'up', detail: '' },
        { kind: 'email', status: 'degraded', detail: '' },
        { kind: 'discord', status: 'off', detail: '' },
      ],
    })]));

    const chips = Array.from(el(fixture).querySelectorAll('.chips .chip'))
      .map(c => (c.textContent ?? '').trim());
    expect(chips).toEqual(['slack', 'email']);
  });

  it('opens the create dialog on the selected container', async () => {
    const { fixture } = render(storeStub([]));

    press(fixture, '+ new agent');
    await settle(fixture);

    expect(el(fixture).querySelector('mc-agent-create-dialog')).not.toBeNull();
    expect(el(fixture).textContent).toContain('NEW AGENT PROFILE — hermes-prod');
  });

  it('takes the dialog away again on cancel', async () => {
    const { fixture } = render(storeStub([]));
    press(fixture, '+ new agent');
    await settle(fixture);

    el(fixture).querySelector<HTMLButtonElement>('.modal-actions .btn.ghost')!.click();
    fixture.detectChanges();

    expect(el(fixture).querySelector('mc-agent-create-dialog')).toBeNull();
  });

  it('offers nothing to create when no container is selected', () => {
    const store = storeStub([]);
    store.containers.selected.set(null as never);
    const { fixture } = render(store);

    expect(el(fixture).querySelector<HTMLButtonElement>('.page-head .btn')!.disabled).toBe(true);
  });
});
