import { computed, inject, Injectable, signal } from '@angular/core';
import { ApiFramework, ApiPresentation, FrameworkCapability } from '../hermes-api';
import { HERMES_PRESENTATION } from '../hermes-commands';
import { StoreContext } from './store-context';

/** What Hermes does not do, and so what a framework this list does not carry is not offered. */
const NOT_HERMES: FrameworkCapability[] = ['FILES', 'RUNS'];

/**
 * The agent frameworks the server manages, and what each can be asked to do.
 *
 * Read once: the list is fixed for the life of the server process. Until it lands — and
 * against a backend too old to serve it — the list is empty, every framework id is unknown,
 * and an unknown framework {@link supports} all that Hermes does, which is exactly the
 * dashboard as it was when Hermes was the only one.
 */
@Injectable({ providedIn: 'root' })
export class FrameworkStore {
  readonly frameworks = signal<ApiFramework[]>([]);

  /** True when there is a choice to make, and so a reason to say which one a container runs. */
  readonly multiple = computed(() => this.frameworks().length > 1);

  /** The framework a deploy means when it names none, or null before the list has loaded. */
  readonly fallback = computed(() =>
    this.frameworks().find(f => f.isDefault) ?? this.frameworks()[0] ?? null);

  private readonly ctx = inject(StoreContext);

  /** Loads the list unless it is already here. A failure stays quiet and leaves it empty. */
  async refresh(): Promise<void> {
    if (this.frameworks().length) return;
    try {
      this.frameworks.set(await this.ctx.api.frameworks());
    } catch { /* an older backend has no such route — everything stays offered */ }
  }

  /** The name to show an operator; the id itself for a framework this list does not carry. */
  label(id: string): string {
    return this.frameworks().find(f => f.id === id)?.label ?? id;
  }

  /** Whether `capability` is worth offering on a container of framework `id`. */
  supports(id: string | null | undefined, capability: FrameworkCapability): boolean {
    const framework = this.frameworks().find(f => f.id === id);
    return framework ? framework.capabilities.includes(capability) : !NOT_HERMES.includes(capability);
  }

  /** How framework `id` names its files and opens a session; Hermes' way for an unknown one. */
  presentation(id: string | null | undefined): ApiPresentation {
    return this.frameworks().find(f => f.id === id)?.presentation ?? HERMES_PRESENTATION;
  }
}
