import { accessToken, signInRequired } from './access-token';

/**
 * The one place that talks to `fetch`. Every resource client under this folder
 * composes a path and hands it to {@link ApiHttp.req} — so timeouts, the JSON
 * content type, error-body unwrapping and the empty-body case are decided once.
 */
/**
 * The budget for a one-shot write that runs hermes inside a container many times over — a
 * profile create is some thirty `hermes config set` invocations at half a second each before
 * a blueprint's own files, skills and keys are written. The 15 s default is sized for polls,
 * and a deploy that outlived it was reported as a timeout while it went on to finish.
 */
export const CONTAINER_WRITE_TIMEOUT_MS = 120_000;

export class ApiHttp {
  private readonly base: string;

  constructor(apiBaseUrl: string) {
    this.base = normalizeBase(apiBaseUrl);
  }

  async req<T>(path: string, init?: RequestInit, timeoutMs = 15_000): Promise<T> {
    const text = await (await this.send(path, init, timeoutMs)).text();
    return (text ? JSON.parse(text) : undefined) as T;
  }

  /** A GET whose body is a file to save rather than JSON to parse — a session export. */
  async blob(path: string, timeoutMs: number): Promise<Blob> {
    return (await this.send(path, undefined, timeoutMs)).blob();
  }

  private async send(path: string, init: RequestInit | undefined, timeoutMs: number): Promise<Response> {
    if (signInRequired()) throw new Error('sign in required');
    const token = accessToken();
    const res = await fetch(this.base + path, {
      headers: {
        'Content-Type': 'application/json',
        ...(token && { Authorization: `Bearer ${token}` }),
      },
      // abort a hung request so the pollers can't pile up pending fetches across
      // ticks when the backend is slow; callers override with their own signal
      signal: AbortSignal.timeout(timeoutMs),
      ...init,
    });
    if (res.status === 401) signInRequired.set(true);
    if (!res.ok) {
      let detail = `${res.status}`;
      try {
        const body = await res.json();
        if (body?.error) detail = body.error;
      } catch { /* non-json error body */ }
      throw new Error(detail);
    }
    return res;
  }

  /** Whether the backend takes `token`. Throws when it could not be asked, which is not a no. */
  async accepts(token: string): Promise<boolean> {
    const res = await fetch(`${this.base}/api/server/info`, {
      headers: { Authorization: `Bearer ${token}` },
      signal: AbortSignal.timeout(15_000),
    });
    if (!res.ok && res.status !== 401) throw new Error(`${res.status}`);
    return res.ok;
  }

  /** GET shorthand — the default for every read endpoint. */
  get<T>(path: string, timeoutMs?: number): Promise<T> {
    return this.req<T>(path, undefined, timeoutMs);
  }

  post<T>(path: string, body?: unknown, timeoutMs?: number): Promise<T> {
    return this.req<T>(path, { method: 'POST', ...bodyInit(body) }, timeoutMs);
  }

  put<T>(path: string, body?: unknown): Promise<T> {
    return this.req<T>(path, { method: 'PUT', ...bodyInit(body) });
  }

  patch<T>(path: string, body?: unknown): Promise<T> {
    return this.req<T>(path, { method: 'PATCH', ...bodyInit(body) });
  }

  delete<T>(path: string): Promise<T> {
    return this.req<T>(path, { method: 'DELETE' });
  }
}

function bodyInit(body: unknown): RequestInit {
  return body === undefined ? {} : { body: JSON.stringify(body) };
}

/** Drops trailing slashes, so a configured base written with one and one written without
 *  address the same endpoint. Shared with {@link terminalSocketUrl}: the WebSocket endpoint
 *  hangs off the same base, and the two must not disagree about what it is. */
export const normalizeBase = (apiBaseUrl: string): string => apiBaseUrl.replace(/\/+$/, '');

/** Percent-encodes one path segment. Ids and profile names are operator input,
 *  so an unescaped `/` or `..` would address a different endpoint. */
export const seg = (value: string | number): string => encodeURIComponent(String(value));
