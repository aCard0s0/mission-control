import { signal } from '@angular/core';

/**
 * The shared secret the backend asks of every call, as this browser remembers it.
 *
 * <p>In `localStorage` rather than a cookie because storage is scoped to the full origin: a
 * cookie for `localhost` is also sent to every other port on it, which is where agent containers
 * publish theirs.
 */
const KEY = 'mc-access-token';

/** What the server agrees to speak; the token rides beside it. See `AccessToken.java`. */
const SUBPROTOCOL = 'mission-control';

/** True once the backend has refused this browser. The shell shows the sign-in form instead of
 *  its pages, and {@link ApiHttp} stops asking — the polls would otherwise keep failing behind it. */
export const signInRequired = signal(false);

export function accessToken(): string {
  try {
    return localStorage.getItem(KEY) ?? '';
  } catch { /* private mode */ }
  return '';
}

export function saveAccessToken(token: string): void {
  localStorage.setItem(KEY, token);
}

/** A browser cannot set a header on a WebSocket, so the token goes in the one it can influence. */
export function terminalProtocols(): string[] {
  const token = accessToken();
  return token ? [SUBPROTOCOL, `bearer.${token}`] : [];
}
