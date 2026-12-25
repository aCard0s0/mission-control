import { describe, expect, it, vi } from 'vitest';
import { FRAMEWORKS } from '../../testing/models';
import { testSlices } from '../../testing/store';

describe('FrameworkStore', () => {
  it('offers everything on a framework it has never heard of', () => {
    // an older backend names no framework, and a container can be listed before this list
    // lands — either way Hermes must not lose a tab it had before a second framework existed
    const { frameworks } = testSlices();
    frameworks.frameworks.set(FRAMEWORKS);

    expect(frameworks.supports('', 'CRON')).toBe(true);
    expect(frameworks.supports(undefined, 'PAUSE')).toBe(true);
    expect(frameworks.supports('some-future-framework', 'SESSIONS')).toBe(true);
  });

  it('offers everything while the list has not loaded', () => {
    const { frameworks } = testSlices();

    expect(frameworks.supports('openclaw', 'CRON')).toBe(true);
    expect(frameworks.multiple()).toBe(false);
    expect(frameworks.fallback()).toBeNull();
  });

  it('withholds exactly what a known framework lacks', () => {
    const { frameworks } = testSlices();
    frameworks.frameworks.set(FRAMEWORKS);

    expect(frameworks.supports('openclaw', 'CRON')).toBe(false);
    expect(frameworks.supports('openclaw', 'SETUP')).toBe(false);
    expect(frameworks.supports('openclaw', 'SKILLS')).toBe(true);
    expect(frameworks.supports('hermes', 'CRON')).toBe(true);
  });

  it('does not offer an unknown framework what Hermes itself has not got', () => {
    const { frameworks } = testSlices();
    expect(frameworks.supports('hermes', 'RUNS')).toBe(false);
    expect(frameworks.supports('hermes', 'FILES')).toBe(false);
  });

  it('names a framework by its label, and an unknown one by its id', () => {
    const { frameworks } = testSlices();
    frameworks.frameworks.set(FRAMEWORKS);

    expect(frameworks.label('openclaw')).toBe('OpenClaw');
    expect(frameworks.label('mystery')).toBe('mystery');
  });

  it('falls back to the flagged default, or the first when none is flagged', () => {
    const { frameworks } = testSlices();
    frameworks.frameworks.set([FRAMEWORKS[1], FRAMEWORKS[0]]);
    expect(frameworks.fallback()?.id).toBe('hermes');

    frameworks.frameworks.set([FRAMEWORKS[1]]);
    expect(frameworks.fallback()?.id).toBe('openclaw');
  });

  it('reads the list once — it cannot change while the server is up', async () => {
    const list = vi.fn().mockResolvedValue(FRAMEWORKS);
    const { frameworks } = testSlices({ frameworks: list });

    await frameworks.refresh();
    await frameworks.refresh();

    expect(list).toHaveBeenCalledTimes(1);
    expect(frameworks.multiple()).toBe(true);
  });

  it('stays empty and quiet against a backend that has no such route', async () => {
    const { frameworks, ctx } = testSlices({ frameworks: vi.fn().mockRejectedValue(new Error('404')) });

    await frameworks.refresh();

    expect(frameworks.frameworks()).toEqual([]);
    expect(ctx.toasts()).toEqual([]);
  });
});
