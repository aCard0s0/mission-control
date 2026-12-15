import '@angular/compiler';
import { TestBed } from '@angular/core/testing';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { accessToken, saveAccessToken, signInRequired, terminalProtocols } from '../core/api/access-token';
import { HermesApi } from '../core/hermes-api';
import { button, el, settle, text } from '../testing/dom';
import { provideStores } from '../testing/store';
import { SignIn } from './sign-in';

const answer = (status: number) =>
  vi.fn((_url: string, _init: RequestInit) => Promise.resolve(new Response('{}', { status })));

const sentAuthorization = (fetchStub: ReturnType<typeof answer>, call = 0): string | undefined =>
  (fetchStub.mock.calls[call][1].headers as Record<string, string>)['Authorization'];

describe('access token', () => {
  beforeEach(() => { localStorage.clear(); signInRequired.set(false); });
  afterEach(() => { localStorage.clear(); signInRequired.set(false); vi.unstubAllGlobals(); });

  it('rides on every request and beside the terminal subprotocol once saved', async () => {
    const fetchStub = answer(200);
    vi.stubGlobal('fetch', fetchStub);
    const api = new HermesApi('');

    await api.hosts.list();
    expect(sentAuthorization(fetchStub)).toBeUndefined();
    expect(terminalProtocols()).toEqual([]);

    saveAccessToken('s3cret');
    await api.hosts.list();
    expect(sentAuthorization(fetchStub, 1)).toBe('Bearer s3cret');
    expect(terminalProtocols()).toEqual(['mission-control', 'bearer.s3cret']);
  });

  it('stops asking after a refusal, so the polls do not hammer a closed door', async () => {
    const fetchStub = answer(401);
    vi.stubGlobal('fetch', fetchStub);
    const api = new HermesApi('');

    await expect(api.hosts.list()).rejects.toThrow('401');
    expect(signInRequired()).toBe(true);
    await expect(api.hosts.list()).rejects.toThrow('sign in required');
    expect(fetchStub).toHaveBeenCalledTimes(1);
  });

  const signIn = async (token: string) => {
    TestBed.resetTestingModule();
    TestBed.configureTestingModule({ providers: provideStores({ ctx: { api: new HermesApi('') } }) });
    const fixture = TestBed.createComponent(SignIn);
    const restart = vi.fn();
    (fixture.componentInstance as unknown as { restart: () => void }).restart = restart;
    fixture.detectChanges();
    await settle(fixture);   // a form control registers itself a tick after the first paint
    const input = el(fixture).querySelector('input')!;
    input.value = token;
    input.dispatchEvent(new Event('input'));
    await settle(fixture);
    // a detached form does not submit on a click in jsdom, so the button's effect is stated
    expect(button(fixture, 'sign in').disabled).toBe(false);
    el(fixture).querySelector('form')!.dispatchEvent(new Event('submit'));
    await settle(fixture);
    await settle(fixture);
    return { fixture, restart };
  };

  it('adopts a token the backend accepts, and starts over with it', async () => {
    const fetchStub = answer(200);
    vi.stubGlobal('fetch', fetchStub);
    signInRequired.set(true);

    const { restart } = await signIn('  s3cret\n');

    expect(sentAuthorization(fetchStub)).toBe('Bearer s3cret');
    expect(accessToken()).toBe('s3cret');
    expect(restart).toHaveBeenCalledOnce();
  });

  it('keeps nothing when the token is refused, or when nobody could be asked', async () => {
    vi.stubGlobal('fetch', answer(401));
    const refused = await signIn('wrong');
    expect(text(refused.fixture)).toContain('that token was not accepted');

    vi.stubGlobal('fetch', answer(502));
    const down = await signIn('s3cret');
    expect(text(down.fixture)).toContain('could not sign in: 502');

    expect(accessToken()).toBe('');
    expect(refused.restart).not.toHaveBeenCalled();
    expect(down.restart).not.toHaveBeenCalled();
  });
});
