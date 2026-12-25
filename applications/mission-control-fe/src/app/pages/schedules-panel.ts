import { ChangeDetectionStrategy, Component, DestroyRef, effect, inject, untracked } from '@angular/core';
import { ago, until } from '../core/format';
import { ApiSchedule, ApiScheduleStep, ScheduleAction } from '../core/hermes-api';
import { ContainerStore } from '../core/store/container-store';
import { ScheduleStore } from '../core/store/schedule-store';
import { Confirm } from '../shared/confirm';
import { StatusDot } from '../shared/status-dot';

const POLL_MS = 10_000;

/** The schedules that run several agents in order: how they are doing, and the ways to steer them. */
@Component({
  selector: 'mc-schedules-panel',
  changeDetection: ChangeDetectionStrategy.OnPush,
  imports: [StatusDot],
  templateUrl: './schedules-panel.html',
  styleUrl: './schedules-panel.scss',
})
export class SchedulesPanel {
  protected readonly schedules = inject(ScheduleStore);
  private readonly containers = inject(ContainerStore);
  private readonly confirm = inject(Confirm);

  protected readonly ago = ago;
  protected readonly until = until;

  constructor() {
    effect(() => {
      if (this.containers.selected() && this.schedules.offered()) {
        untracked(() => void this.schedules.refresh());
      }
    });
    const timer = setInterval(() => { if (!document.hidden) void this.schedules.refresh(); }, POLL_MS);
    inject(DestroyRef).onDestroy(() => clearInterval(timer));
  }

  /** The steps in the order they run, the final one last. */
  protected steps(s: ApiSchedule): ApiScheduleStep[] {
    return s.finalStep ? [...s.steps, s.finalStep] : s.steps;
  }

  /** What step `i` is doing right now, or how it ended last. */
  protected statusOf(s: ApiSchedule, i: number): string {
    return s.current?.step === i + 1 ? 'running' : this.steps(s)[i].last?.status ?? 'never ran';
  }

  protected act(s: ApiSchedule, action: ScheduleAction): void {
    void this.schedules.act(s.id, action);
  }

  protected async stop(s: ApiSchedule, now: boolean): Promise<void> {
    const running = now ? 'The running step is cancelled' : 'A running step finishes';
    if (!await this.confirm.ask({
      title: 'stop schedule',
      message: `Ends “${s.name}” for good. ${running}, the steps after it are dropped${s.finalStep ? ', and the final step runs' : ''}.`,
      action: now ? 'stop now' : 'stop',
    })) return;
    this.act(s, now ? 'stop-now' : 'stop');
  }

  protected async remove(s: ApiSchedule): Promise<void> {
    if (!await this.confirm.ask({
      title: 'delete schedule',
      message: `Deletes “${s.name}” and its history${s.state === 'ended' ? '' : ', without its final step'}. The runs it made stay with their agents.`,
    })) return;
    void this.schedules.remove(s.id);
  }
}
