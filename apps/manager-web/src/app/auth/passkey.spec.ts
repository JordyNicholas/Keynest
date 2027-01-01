import { createEnvironmentInjector, DestroyRef, EnvironmentInjector } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { Passkeys } from './passkey';

/** The browser's prompt belongs to the page or dialog that asked for it. */
describe('Passkey prompts', () => {
  const REQUEST = { challenge: 'c3ludGhldGlj', rpId: 'localhost' };
  const CREATION = { challenge: 'c3ludGhldGlj', rp: { id: 'localhost', name: 'Keynest' }, pubKeyCredParams: [{ type: 'public-key', alg: -7 }],
    user: { id: 'c3ludGhldGlj', name: 'owner@example.invalid', displayName: 'owner@example.invalid' } };
  function owner(): { injector: EnvironmentInjector; ref: DestroyRef } {
    const injector = createEnvironmentInjector([], TestBed.inject(EnvironmentInjector));
    return { injector, ref: injector.get(DestroyRef) };
  }
  /** A prompt that stays open until it is aborted, as the browser's does. */
  function openPrompt(kind: 'get' | 'create') {
    let aborted: AbortSignal | undefined;
    const spy = vi.spyOn(navigator.credentials, kind).mockImplementation((options?: { signal?: AbortSignal }) => new Promise<Credential | null>((_, reject) => {
      aborted = options?.signal;
      options?.signal?.addEventListener('abort', () => reject(new DOMException('closed', 'AbortError')));
    }));
    return { spy, signal: () => aborted };
  }
  afterEach(() => vi.restoreAllMocks());

  for (const kind of ['get', 'create'] as const) {
    it(`closes an open ${kind} prompt when its page goes, and reports it as cancelled`, async () => {
      const prompt = openPrompt(kind);
      const { injector, ref } = owner();
      const outcome = TestBed.inject(Passkeys)[kind](kind === 'get' ? REQUEST : CREATION, ref);
      expect(prompt.signal()?.aborted).toBe(false);
      injector.destroy();
      expect(prompt.signal()?.aborted).toBe(true);
      expect(await outcome).toEqual({ outcome: 'cancelled' });
    });
  }

  it('opens no prompt for a page that is already gone, and leaves a finished one alone', async () => {
    const { injector, ref } = owner();
    const spy = vi.spyOn(navigator.credentials, 'get').mockRejectedValue(new DOMException('closed', 'NotAllowedError'));
    expect(await TestBed.inject(Passkeys).get(REQUEST, ref)).toEqual({ outcome: 'cancelled' });
    const signal = spy.mock.calls[0][0]?.signal;
    injector.destroy();
    expect(signal?.aborted).toBe(false);
    expect(await TestBed.inject(Passkeys).get(REQUEST, ref)).toEqual({ outcome: 'cancelled' });
    expect(spy).toHaveBeenCalledTimes(1);
  });
});
