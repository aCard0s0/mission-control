import '@angular/compiler';
import { describe, expect, it, vi } from 'vitest';
import { FRAMEWORKS, apiSchedule, scheduleStep } from '../../testing/models';
import { apiContainer, liveError, loadedAgentSlices } from '../../testing/store';

const loaded = async (schedules: Record<string, unknown>, framework = 'claude-code') => {
  const slices = await loadedAgentSlices({ schedules }, { containers: [apiContainer({ framework })] });
  slices.frameworks.frameworks.set(FRAMEWORKS);
  return slices;
};

describe('ScheduleStore', () => {
  it('keeps what a job cannot say, and leaves the rest to the job list', async () => {
    const list = vi.fn().mockResolvedValue([
      apiSchedule('team'),
      apiSchedule('job', { steps: [scheduleStep('a')] }),
      apiSchedule('conditional', { steps: [scheduleStep('a', { when: { files: '*.md' } })] }),
      apiSchedule('with an end', { steps: [scheduleStep('a')], finalStep: scheduleStep('b') }),
    ]);
    const { schedules } = await loaded({ list });
    await schedules.refresh();

    expect(list).toHaveBeenCalledWith('dh-local', 'c-1');
    expect(schedules.forSelectedContainer().map(s => s.id)).toEqual(['team', 'conditional', 'with an end']);

    list.mockRejectedValue(new Error('down'));
    await schedules.refresh();
    expect(schedules.forSelectedContainer()).toHaveLength(3);
  });

  it('shows what an action made of it, and says why one was refused', async () => {
    const act = vi.fn().mockResolvedValue(apiSchedule('team', { state: 'paused' }));
    const remove = vi.fn().mockResolvedValue(undefined);
    const { ctx, schedules } = await loaded({ list: vi.fn().mockResolvedValue([apiSchedule('team')]), act, remove });
    await schedules.refresh();

    await schedules.act('team', 'pause');
    expect(schedules.forSelectedContainer()[0].state).toBe('paused');

    act.mockRejectedValue(new Error('it is over'));
    remove.mockRejectedValueOnce(new Error('still running'));
    await schedules.act('team', 'stop-now');
    expect(liveError(ctx)).toContain('schedule stop now failed: it is over');
    await schedules.remove('team');
    expect(liveError(ctx)).toContain('still running');
    expect(schedules.forSelectedContainer()).toHaveLength(1);

    await schedules.remove('team');
    expect(schedules.forSelectedContainer()).toHaveLength(0);
  });

  it('does not ask on behalf of a framework with its own scheduler', async () => {
    const list = vi.fn();
    const { schedules } = await loaded({ list }, 'hermes');
    await schedules.refresh();
    expect(schedules.offered()).toBe(false);
    expect(list).not.toHaveBeenCalled();
  });
});
