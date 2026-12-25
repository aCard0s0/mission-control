import { computed, inject, Injectable, signal } from '@angular/core';
import { ApiSchedule, ScheduleAction } from '../hermes-api';
import { ContainerStore } from './container-store';
import { FrameworkStore } from './framework-store';
import { StoreContext } from './store-context';

/**
 * A schedule that is more than one agent's job: several steps, a condition or a final step. The
 * rest are listed as jobs by {@link JobStore}, which can edit them.
 */
const beyondAJob = (s: ApiSchedule): boolean =>
  s.steps.length > 1 || s.finalStep !== null || !!s.steps[0].when;

/** The schedules Mission Control runs for the selected container's agents. */
@Injectable({ providedIn: 'root' })
export class ScheduleStore {
  private readonly schedules = signal<ApiSchedule[]>([]);

  readonly forSelectedContainer = computed(() =>
    this.schedules().filter(s => s.containerId === this.containers.selectedContainerId()));

  /** Whether the selected container's framework leaves its schedules to Mission Control. */
  readonly offered = computed(() =>
    this.frameworks.supports(this.containers.selected()?.framework, 'RUNS'));

  private readonly ctx = inject(StoreContext);
  private readonly containers = inject(ContainerStore);
  private readonly frameworks = inject(FrameworkStore);

  /** Quiet on failure: the last known state stays, and the next poll is the retry. */
  async refresh(): Promise<void> {
    const container = this.containers.selected();
    if (!container || !this.offered()) return;
    try {
      const found = await this.ctx.api.schedules.list(container.hostId, container.id);
      this.schedules.set(found.filter(beyondAJob));
    } catch { /* see above */ }
  }

  async act(id: string, action: ScheduleAction): Promise<void> {
    try {
      const now = await this.ctx.api.schedules.act(id, action);
      this.schedules.update(list => list.map(s => s.id === id ? now : s));
    } catch (e) {
      this.ctx.toastFailure(`schedule ${action.replace('-', ' ')}`, e);
    }
  }

  async remove(id: string): Promise<void> {
    try {
      await this.ctx.api.schedules.remove(id);
      this.schedules.update(list => list.filter(s => s.id !== id));
    } catch (e) {
      this.ctx.toastFailure('schedule delete', e);
    }
  }
}
