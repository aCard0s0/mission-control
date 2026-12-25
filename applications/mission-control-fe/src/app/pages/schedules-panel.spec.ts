import '@angular/compiler';
import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { describe, expect, it, vi } from 'vitest';
import { ApiSchedule } from '../core/hermes-api';
import { SchedulesPanel } from './schedules-panel';
import { button, press, settle, stubConfirm, text } from '../testing/dom';
import { apiSchedule, scheduleStep } from '../testing/models';
import { provideStores } from '../testing/store';

const render = async (schedules: ApiSchedule[], { offered = true, answer = true } = {}) => {
  const store = {
    containers: { selected: signal({ id: 'c-1' }) },
    schedules: {
      forSelectedContainer: signal(schedules), offered: signal(offered),
      refresh: vi.fn().mockResolvedValue(undefined),
      act: vi.fn().mockResolvedValue(undefined), remove: vi.fn().mockResolvedValue(undefined),
    },
  };
  TestBed.resetTestingModule();
  TestBed.configureTestingModule({ providers: [...provideStores(store)] });
  const ask = stubConfirm(answer);
  const fixture = TestBed.createComponent(SchedulesPanel);
  await settle(fixture);
  return { fixture, store: store.schedules, ask };
};

describe('SchedulesPanel', () => {
  it('says how a schedule and each of its steps are doing', async () => {
    const { fixture, store } = await render([apiSchedule('s-1', {
      repeat: 48, started: 5, done: 3, failed: 1, skipped: 2,
      current: { step: 2, agent: 'validator', runId: 'r-1', cycleStartedAt: 1 },
      steps: [
        scheduleStep('researcher', { last: { status: 'ok', at: 1, runId: 'r-0', result: 'found 3', error: null } }),
        scheduleStep('validator', { when: { files: 'board/*.md' } }),
      ],
      finalStep: scheduleStep('deployer'),
    })]);

    expect(store.refresh).toHaveBeenCalled();
    expect(text(fixture)).toContain('5 of 48 started · 3 done · 1 failed · 2 skipped');
    expect(text(fixture)).toContain('found 3');
    expect(text(fixture)).toContain('when board/*.md');
    const steps = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('summary'))
      .map(s => s.querySelector('.word')!.textContent);
    expect(steps).toEqual(['ok', 'running', 'never ran']);
    expect(button(fixture, 'run now').disabled).toBe(true);
    expect(button(fixture, 'delete').disabled).toBe(true);
  });

  it('pauses at once, but asks before it ends one for good', async () => {
    const { fixture, store, ask } = await render([apiSchedule('s-1', {
      finalStep: scheduleStep('deployer'),
      current: { step: 1, agent: 'researcher', runId: 'r-1', cycleStartedAt: 1 },
    })]);
    press(fixture, 'pause');
    expect(store.act).toHaveBeenCalledWith('s-1', 'pause');

    press(fixture, 'stop');
    await settle(fixture);
    expect(ask.mock.lastCall![0].message).toContain('A running step finishes');
    expect(ask.mock.lastCall![0].message).toContain('the final step runs');
    expect(store.act).toHaveBeenLastCalledWith('s-1', 'stop');

    press(fixture, 'stop now');
    await settle(fixture);
    expect(ask.mock.lastCall![0].message).toContain('is cancelled');
    expect(store.act).toHaveBeenLastCalledWith('s-1', 'stop-now');
  });

  it('offers a paused one to be resumed and an ended one only to be deleted', async () => {
    const { fixture, store } = await render([
      apiSchedule('s-1', { state: 'paused' }),
      apiSchedule('s-2', { state: 'ended', endReason: 'container_gone', endedAt: 1, nextRunAt: null }),
    ]);
    const labels = Array.from((fixture.nativeElement as HTMLElement).querySelectorAll('.schedule'))
      .map(row => Array.from(row.querySelectorAll('button')).map(b => b.textContent!.trim()));
    expect(labels).toEqual([['resume', 'run now', 'stop', 'delete'], ['delete']]);
    expect(text(fixture)).toContain('(container gone)');

    press(fixture, 'resume');
    expect(store.act).toHaveBeenCalledWith('s-1', 'resume');
    press(fixture, 'delete', '.schedule:nth-child(2)');
    await settle(fixture);
    expect(store.remove).toHaveBeenCalledWith('s-2');
  });

  it('does nothing when the question is answered with no', async () => {
    const { fixture, store } = await render([apiSchedule('s-1')], { answer: false });
    press(fixture, 'stop');
    press(fixture, 'delete');
    await settle(fixture);
    expect(store.act).not.toHaveBeenCalled();
    expect(store.remove).not.toHaveBeenCalled();
  });

  it('is not there for a framework that keeps its own jobs', async () => {
    const { fixture, store } = await render([], { offered: false });
    expect(text(fixture).trim()).toBe('');
    expect(store.refresh).not.toHaveBeenCalled();
  });
});
