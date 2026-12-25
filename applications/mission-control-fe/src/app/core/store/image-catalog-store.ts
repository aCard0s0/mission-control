import { inject, Injectable, signal } from '@angular/core';
import { ApiImageTags } from '../hermes-api';
import { mapPool } from '../map-pool';
import { HermesContainer, ImageCatalog } from '../models';
import { ContainerStore } from './container-store';
import { HostStore } from './host-store';
import { StoreContext } from './store-context';
import { toImageCatalog } from './wire-mappers';

/** Published tags change on the order of days, and each lookup probes the
 *  daemon — so a cached catalog is reused for this long. */
const CATALOG_TTL = 300_000;

/** Where one framework's catalog on one host is kept. Each framework has its own image
 *  repository, so a host alone does not name a tag list. */
export const catalogKey = (hostId: string, framework: string): string => `${hostId}/${framework}`;

/**
 * Merged registry + local image tags per docker host and framework, behind a TTL cache.
 * Advisory data: a failed refresh keeps the last catalog and never toasts.
 */
@Injectable({ providedIn: 'root' })
export class ImageCatalogStore {
  /** Keyed by {@link catalogKey}; read one container's through {@link catalogOf}. */
  readonly catalog = signal<Record<string, ImageCatalog>>({});

  private readonly inFlight = new Set<string>();

  private readonly ctx = inject(StoreContext);
  private readonly containers = inject(ContainerStore);
  private readonly hosts = inject(HostStore);

  /** Raw tag list for the deploy picker, which shows remote tags too. */
  tags(hostId: string, framework = ''): Promise<ApiImageTags> {
    return this.ctx.api.containers.imageTags(hostId, framework);
  }

  async refresh(hostId: string, framework = '', force = false): Promise<void> {
    const key = catalogKey(hostId, framework);
    if (!hostId || this.inFlight.has(key)) return;
    const known = this.catalog()[key];
    if (!force && known && Date.now() - known.fetchedAt < CATALOG_TTL) return;
    this.inFlight.add(key);
    try {
      const catalog = toImageCatalog(await this.ctx.api.containers.imageTags(hostId, framework));
      this.catalog.update(m => ({ ...m, [key]: catalog }));
    } catch {
      /* registry or daemon hiccup — keep the last catalog */
    } finally {
      this.inFlight.delete(key);
    }
  }

  /** Refreshes every (connected host, framework) pair that actually runs containers. */
  async refreshAll(force = false): Promise<void> {
    const connected = new Set(this.hosts.hosts().filter(h => h.status === 'connected').map(h => h.id));
    const pairs = new Map<string, HermesContainer>();
    for (const c of this.containers.containers()) {
      if (connected.has(c.hostId)) pairs.set(catalogKey(c.hostId, c.framework), c);
    }
    await mapPool([...pairs.values()], 4, c => this.refresh(c.hostId, c.framework, force));
  }
}

/** The catalog a container's version, update badge and update targets are read against —
 *  its own framework's, never merely its host's. */
export const catalogOf = (
  catalogs: Record<string, ImageCatalog>, c: HermesContainer,
): ImageCatalog | undefined => catalogs[catalogKey(c.hostId, c.framework)];
