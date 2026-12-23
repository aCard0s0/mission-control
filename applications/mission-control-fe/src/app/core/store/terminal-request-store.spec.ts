import { TestBed } from '@angular/core/testing';
import { describe, expect, it } from 'vitest';
import { TerminalRequestStore } from './terminal-request-store';
import { agent, container, FRAMEWORKS } from '../../testing/models';
import { storeSlices } from '../../testing/store';

/** The store as the app builds it, knowing every framework. */
const terminal = (): TerminalRequestStore => {
  storeSlices().frameworks.frameworks.set(FRAMEWORKS);
  return TestBed.inject(TerminalRequestStore);
};

describe('TerminalRequestStore', () => {
  it('numbers every request, so an identical target still reads as a new one', () => {
    const store = terminal();

    store.open();
    expect(store.request()).toEqual({ seq: 1 });

    store.open({ containerId: 'c-1' });
    store.open({ containerId: 'c-1' });
    expect(store.request()).toEqual({ containerId: 'c-1', seq: 3 });
  });

  it('starts with nothing to act on', () => {
    expect(terminal().request()).toBeNull();
  });
});

describe('TerminalRequestStore agent shells', () => {
  const c = container('c-1', { hostId: 'dh-edge' });

  it('pins the tab to the profile and drops straight into its session', () => {
    const store = terminal();

    store.openAgentShell(agent('atlas'), c);

    expect(store.request()).toEqual({
      seq: 1,
      hostId: 'dh-edge',
      containerId: 'c-1',
      // the profile's own name labels the tab, not the container it happens to run in
      label: 'atlas',
      // what lets a second click focus this tab instead of stacking another shell
      agentKey: 'atlas',
      command: 'hermes -p atlas',
    });
  });

  it('invokes the default profile bare, the way hermes takes it', () => {
    const store = terminal();

    store.openAgentShell(agent('default'), c);

    expect(store.request()?.command).toBe('hermes');
  });

  it('speaks the CLI of the framework the container runs, or none', () => {
    const typed = (framework: string, name: string) => {
      const store = terminal();
      store.openAgentShell(agent(name), { ...c, framework });
      return store.request()?.command;
    };

    expect(typed('claude-code', 'atlas')).toBe('claude-agent atlas');
    expect(typed('claude-code', 'default')).toBe('claude-agent default');
    expect(typed('claude-code', '$(id)')).toBeUndefined();
    expect(typed('openclaw', 'atlas')).toBeUndefined();
    expect(typed('some-future-framework', 'atlas')).toBe('hermes -p atlas');
  });

  it('opens a plain shell for a name it will not type blind', () => {
    const store = terminal();

    store.openAgentShell(agent('a-1', { name: 'atlas; rm -rf /' }), c);

    // the tab is still the profile's — only the command is withheld
    expect(store.request()?.command).toBeUndefined();
    expect(store.request()?.agentKey).toBe('a-1');
  });
});
