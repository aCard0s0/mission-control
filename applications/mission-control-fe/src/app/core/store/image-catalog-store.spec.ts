import { describe, expect, it, vi } from 'vitest';
import { container } from '../../testing/models';
import { apiContainer, testSlices } from '../../testing/store';
import { catalogKey, catalogOf } from './image-catalog-store';

/** Each framework's image has its own tags; the stub answers by which was asked for. */
const imageTags = () => vi.fn((_hostId: string, framework: string) => Promise.resolve(
  framework === 'openclaw'
    ? { repository: 'openclaw/openclaw', tags: ['2.1.0'] }
    : { repository: 'nousresearch/hermes-agent', tags: ['v2026.8.3'] }));

const HOSTS = [{
  id: 'dh-local', name: 'localhost', url: 'unix:///var/run/docker.sock', kind: 'local',
  status: 'connected', engine: null, apiVersion: null, latencyMs: null, note: null,
}];

describe('ImageCatalogStore per (host, framework)', () => {
  it('keeps two frameworks on one host apart', async () => {
    // keyed by host alone, the second read overwrote the first — and an OpenClaw container
    // was then compared against, and offered, Hermes tags
    const tags = imageTags();
    const { images } = testSlices({ containers: { imageTags: tags } });

    await images.refresh('dh-local', 'hermes');
    await images.refresh('dh-local', 'openclaw');

    expect(tags.mock.calls).toEqual([['dh-local', 'hermes'], ['dh-local', 'openclaw']]);
    const catalogs = images.catalog();
    expect(catalogOf(catalogs, container('c-h', { framework: 'hermes' }))?.repository)
      .toBe('nousresearch/hermes-agent');
    expect(catalogOf(catalogs, container('c-o', { framework: 'openclaw' }))?.tags.map(t => t.tag))
      .toEqual(['2.1.0']);
  });

  it('has no catalog for a framework nobody has read on that host', async () => {
    const { images } = testSlices({ containers: { imageTags: imageTags() } });

    await images.refresh('dh-local', 'hermes');

    expect(catalogOf(images.catalog(), container('c-o', { framework: 'openclaw' }))).toBeUndefined();
    expect(Object.keys(images.catalog())).toEqual([catalogKey('dh-local', 'hermes')]);
  });

  it('caches one framework without sparing the other its first read', async () => {
    const tags = imageTags();
    const { images } = testSlices({ containers: { imageTags: tags } });

    await images.refresh('dh-local', 'hermes');
    await images.refresh('dh-local', 'hermes');
    await images.refresh('dh-local', 'openclaw');

    expect(tags).toHaveBeenCalledTimes(2);
  });

  it('refreshes each framework a host actually runs, once', async () => {
    const tags = imageTags();
    const { images, containers, hosts } = testSlices({
      hosts: { list: vi.fn().mockResolvedValue(HOSTS) },
      containers: {
        imageTags: tags,
        list: vi.fn().mockResolvedValue([
          apiContainer({ id: 'c-1', framework: 'hermes' }),
          apiContainer({ id: 'c-2', framework: 'hermes' }),
          apiContainer({ id: 'c-3', framework: 'openclaw' }),
        ]),
      },
    });
    await hosts.refresh();
    await containers.refresh();

    await images.refreshAll();

    expect(tags.mock.calls).toEqual([['dh-local', 'hermes'], ['dh-local', 'openclaw']]);
  });

  it('asks for the default framework when a container does not say which it runs', async () => {
    // an older backend: no `framework` on the container, and no parameter it would not know
    const tags = imageTags();
    const { images, containers, hosts } = testSlices({
      hosts: { list: vi.fn().mockResolvedValue(HOSTS) },
      containers: {
        imageTags: tags,
        list: vi.fn().mockResolvedValue([{ ...apiContainer(), framework: undefined }]),
      },
    });
    await hosts.refresh();
    await containers.refresh();

    await images.refreshAll();

    expect(tags.mock.calls).toEqual([['dh-local', '']]);
    expect(catalogOf(images.catalog(), containers.containers()[0])?.repository)
      .toBe('nousresearch/hermes-agent');
  });
});
