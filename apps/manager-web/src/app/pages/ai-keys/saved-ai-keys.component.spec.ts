import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { MatDialog } from '@angular/material/dialog';
import { provideRouter } from '@angular/router';
import { Subject, of } from 'rxjs';
import { AuthService, BROWSER_CSRF_HEADER } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { AiProviders } from '../ai-providers';
import { SavedAiKeys } from './saved-ai-keys';
import { SavedAiKeysComponent } from './saved-ai-keys.component';

const URL = '/api/v1/account/ai-keys';
const SECRET = 'synthetic-provider-key-1';
const LATER = '2999-01-01T00:00:00Z';
const KEY = { providerId: 'gemini', providerName: 'Google Gemini', savedAt: '2026-12-31T10:00:00Z', lastUsedAt: null, refusedAt: null };
const BOTH = [{ id: 'openai', name: 'OpenAI' }, { id: 'gemini', name: 'Google Gemini' }];
const EMPTY = { available: true, secondFactor: true, providers: BOTH, keys: [] as object[], uses: 0, usesSince: null as string | null, confirmation: null as object | null };
const PROVEN = { until: LATER, usesLeft: 50, saveUntil: LATER };

describe('Saved AI keys (ADR-0041)', () => {
  let http: HttpTestingController;
  let answers: unknown[];
  let ask: ReturnType<typeof vi.fn>;
  let closed: ReturnType<typeof vi.fn>;
  let held: Subject<unknown> | undefined;
  beforeEach(() => {
    sessionStorage.clear();localStorage.clear();
    answers = [];
    closed = vi.fn();
    ask = vi.fn(() => ({ afterClosed: () => held ?? of(answers.shift()), close: closed }));held = undefined;
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(),
      { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' },
      { provide: MatDialog, useValue: { open: ask } }] });
    http = TestBed.inject(HttpTestingController);
    TestBed.inject(AuthService).setBrowserSession('owner@example.invalid', 'session-csrf');
  });
  afterEach(() => {
    http.verify();TestBed.inject(AuthService).clearSession();
    expect(JSON.stringify([{ ...localStorage }, { ...sessionStorage }])).not.toContain(SECRET);
  });

  const listed = (body: object) => http.expectOne({ url: URL, method: 'GET' }).flush(body);
  function open(body: object) {
    const fixture = TestBed.createComponent(SavedAiKeysComponent);fixture.detectChanges();
    listed(body);fixture.detectChanges();
    const host = fixture.nativeElement as HTMLElement;
    const click = (selector: string) => { host.querySelector<HTMLButtonElement>(selector)!.click();fixture.detectChanges(); };
    const submit = (key: string) => {
      host.querySelector<HTMLInputElement>('#saved-key-value')!.value = key;
      host.querySelector('#saved-key-form')!.dispatchEvent(new Event('submit', { cancelable: true }));fixture.detectChanges();
    };
    return { fixture, host, click, submit };
  }

  describe('the section in Account settings', () => {
    it('points to two-step sign-in while it is off, and says when the server has the feature off', () => {
      const off = open({ ...EMPTY, secondFactor: false });
      expect(off.host.querySelector('#saved-keys-two-step a')!.getAttribute('href')).toBe('/account#two-step-sign-in');
      expect(off.host.querySelector('#saved-key-add')).toBeNull();
      const disabled = open({ ...EMPTY, available: false, providers: [], keys: [KEY] });
      expect(disabled.host.querySelector('#saved-keys-off')!.textContent).toContain('You can still remove them');
      expect(disabled.host.querySelector('.saved-key-replace')).toBeNull();
      expect(disabled.host.querySelector('.saved-key-remove')).not.toBeNull();
    });

    it('asks who it is before it sends the key, keeps the key in its field until then, and never shows it again', () => {
      const { fixture, host, click, submit } = open(EMPTY);
      click('#saved-key-add');
      const select = host.querySelector<HTMLSelectElement>('#saved-key-provider')!;
      // No provider is chosen in advance, so no key can go to the wrong one by default (ADR-0042 §1).
      expect(select.value).toBe('');expect(host.querySelector('#saved-key-value')).toBeNull();
      select.value = 'gemini';select.dispatchEvent(new Event('change'));fixture.detectChanges();
      const field = host.querySelector<HTMLInputElement>('#saved-key-value')!;
      expect(field.type).toBe('text');
      expect(field.getAttribute('autocomplete')).toBe('one-time-code');
      expect(field.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write the key to their session files
      submit('has a space');
      expect(host.textContent).toContain('without spaces');expect(ask).not.toHaveBeenCalled();

      answers = [undefined];submit(SECRET);
      expect(ask).toHaveBeenCalledTimes(1);expect(ask.mock.calls[0][1].data).toBe('save');
      http.expectNone({ url: URL, method: 'POST' });
      expect(field.value).toBe(SECRET);

      answers = [PROVEN];submit(SECRET);
      const request = http.expectOne({ url: URL, method: 'POST' });
      expect(field.value).toBe('');
      expect(request.request.body).toEqual({ providerId: 'gemini' });
      expect(request.request.headers.get('X-Keynest-AI-Key')).toBe(SECRET);
      expect(request.request.headers.get(BROWSER_CSRF_HEADER)).toBe('session-csrf');
      expect(host.textContent).toContain('Checking the key with Google Gemini');
      request.flush({ key: KEY, checked: true });
      listed({ ...EMPTY, keys: [KEY], confirmation: PROVEN });fixture.detectChanges();
      expect(host.querySelector('#saved-keys-notice')!.textContent).toBe('Google Gemini accepted this key, and Keynest saved it.');
      expect(host.querySelector('#saved-key-form')).toBeNull();
      expect(host.innerHTML).not.toContain(SECRET);
    });

    it('lets a mistyped key be corrected without a new code, and says when a key could not be checked', () => {
      const { fixture, host, click, submit } = open({ ...EMPTY, keys: [KEY], confirmation: PROVEN });
      click('.saved-key-replace');
      expect(host.querySelector('#saved-key-provider')).toBeNull();
      submit(SECRET);
      http.expectOne({ url: URL, method: 'POST' }).flush({ error: 'AI_KEY_NOT_ACCEPTED' }, { status: 400, statusText: 'Bad Request' });
      fixture.detectChanges();
      expect(host.textContent).toContain('Google Gemini did not accept this key, so Keynest didn’t save it.');
      submit(SECRET);
      http.expectOne({ url: URL, method: 'POST' }).flush({ key: KEY, checked: false });
      listed({ ...EMPTY, keys: [KEY] });fixture.detectChanges();
      expect(ask).not.toHaveBeenCalled();
      expect(host.querySelector('#saved-keys-notice')!.textContent).toContain('couldn’t check it with Google Gemini');
    });

    it('asks again and sends the same key when the server no longer has the proof', () => {
      const { click, submit } = open({ ...EMPTY, keys: [KEY], confirmation: PROVEN });
      click('.saved-key-replace');answers = [PROVEN];submit(SECRET);
      http.expectOne({ url: URL, method: 'POST' }).flush({ error: 'AI_KEY_PROOF_REQUIRED' }, { status: 403, statusText: 'Forbidden' });
      expect(ask).toHaveBeenCalledTimes(1);
      const again = http.expectOne({ url: URL, method: 'POST' });
      expect(again.request.headers.get('X-Keynest-AI-Key')).toBe(SECRET);
      again.flush({ key: KEY, checked: true });listed(EMPTY);
    });

    it('puts the key back in its field when the owner closes that second question', () => {
      const { fixture, host, click, submit } = open({ ...EMPTY, keys: [KEY], confirmation: PROVEN });
      click('.saved-key-replace');answers = [undefined];submit(SECRET);
      http.expectOne({ url: URL, method: 'POST' }).flush({ error: 'AI_KEY_PROOF_REQUIRED' }, { status: 403, statusText: 'Forbidden' });
      fixture.detectChanges();
      const field = host.querySelector<HTMLInputElement>('#saved-key-value')!;
      expect(field.value).toBe(SECRET);expect(field.disabled).toBe(false);
      field.value = '';
    });

    it('finishes quietly when the section closes while the key is being checked, and then starts with that provider', () => {
      const { fixture, click, submit } = open({ ...EMPTY, confirmation: PROVEN });
      const ai = TestBed.inject(AiProviders);
      ai.check();http.expectOne('/api/v1/account/password-policy').flush({ aiProviders: BOTH });
      expect(ai.chosen()).toBeNull();
      click('#saved-key-add');fixture.componentInstance.chooseProvider('gemini');fixture.detectChanges();
      submit(SECRET);
      fixture.destroy();
      http.expectOne({ url: URL, method: 'POST' }).flush({ key: KEY, checked: true });
      listed({ ...EMPTY, keys: [KEY] });
      expect(ai.chosen()?.id).toBe('gemini');
      expect(TestBed.inject(SavedAiKeys).forChosen()?.providerId).toBe('gemini');
    });

    it('moves the focus to the new field, the question and back', async () => {
      const { fixture, host, click } = open({ ...EMPTY, keys: [KEY] });
      document.body.append(host);
      click('.saved-key-replace');await fixture.whenStable();
      expect(document.activeElement?.id).toBe('saved-key-value');
      fixture.componentInstance.cancel();fixture.detectChanges();await fixture.whenStable();
      expect(document.activeElement?.className).toBe('saved-keys-top');
      click('.saved-key-remove');await fixture.whenStable();
      expect(document.activeElement?.id).toBe('saved-key-remove-confirm');
      fixture.componentInstance.cancel();fixture.detectChanges();
      click('#saved-key-add');await fixture.whenStable();
      expect(document.activeElement?.id).toBe('saved-key-value'); // one provider left, so nothing to choose
      host.remove();
    });

    it('says so, and keeps the key in its field, while another saved key is being checked', () => {
      const { fixture, host, click, submit } = open(EMPTY);
      click('#saved-key-add');fixture.componentInstance.chooseProvider('openai');fixture.detectChanges();
      TestBed.inject(SavedAiKeys).asking.set(true);
      submit(SECRET);
      expect(host.textContent).toContain('still checking another saved key');
      expect(host.querySelector<HTMLInputElement>('#saved-key-value')!.value).toBe(SECRET);
      expect(ask).not.toHaveBeenCalled();
      host.querySelector<HTMLInputElement>('#saved-key-value')!.value = '';fixture.destroy();
    });

    it('checks the list when saving gets no answer', () => {
      const { fixture, host, click, submit } = open({ ...EMPTY, keys: [KEY], confirmation: PROVEN });
      click('.saved-key-replace');submit(SECRET);
      http.expectOne({ url: URL, method: 'POST' }).error(new ProgressEvent('error'));
      listed({ ...EMPTY, keys: [KEY] });fixture.detectChanges();
      expect(host.textContent).toContain('Check the list to see whether the key was saved');
    });

    it('removes a key after one question, says where else to revoke it, and takes a missing one as removed', () => {
      const { fixture, host, click } = open({ ...EMPTY, keys: [KEY] });
      const ai = TestBed.inject(AiProviders);
      ai.check();http.expectOne('/api/v1/account/password-policy').flush({ aiProviders: BOTH });
      expect(ai.chosen()?.id).toBe('gemini');
      click('.saved-key-remove');
      http.expectNone(`${URL}/gemini/remove`);
      click('#saved-key-remove-confirm');
      http.expectOne(`${URL}/gemini/remove`).flush({ error: 'AI_SAVED_KEY_MISSING' }, { status: 404, statusText: 'Not Found' });
      listed(EMPTY);fixture.detectChanges();
      expect(ai.chosen()).toBeNull(); // no saved key left, so the owner chooses
      expect(host.querySelector('#saved-keys-notice')!.textContent).toContain('also revoke it at Google.');
      expect(host.querySelector('#saved-keys-list')).toBeNull();
    });

    it('saves a key for the operator’s own server unchecked, and offers none for a server without keys (ADR-0042 §4)', () => {
      const keyed = { id: 'custom-0123456789abcdef012345678', name: 'Rented server', needsKey: true, checksKey: false, ownServer: 'public' };
      const open1 = open({ ...EMPTY, confirmation: PROVEN, providers: [keyed, { ...keyed, id: 'custom-free', name: 'Home', needsKey: false, ownServer: 'private' }] });
      open1.click('#saved-key-add');
      expect(open1.host.querySelector('#saved-key-provider')).toBeNull();
      expect(open1.host.querySelector('#saved-key-check')!.textContent).toContain('can’t check a key for Rented server before saving it');
      open1.submit(SECRET);
      expect(open1.host.textContent).toContain('Saving the key…');
      http.expectOne({ url: URL, method: 'POST' }).flush({ checked: false });
      listed(EMPTY);open1.fixture.detectChanges();
      expect(open1.host.querySelector('#saved-keys-notice')!.textContent).toContain('saved this key for Rented server without checking it');
    });

    it('doesn’t claim to check a key where the provider has no way to (ADR-0042 §7)', () => {
      const { host, click, submit, fixture } = open({ ...EMPTY, confirmation: PROVEN, providers: [{ id: 'zai', name: 'Z.ai', needsKey: true, checksKey: false }] });
      click('#saved-key-add');
      expect(host.querySelector('#saved-key-check')!.textContent).toContain('can’t check a key for Z.ai before saving it');
      submit(SECRET);
      expect(host.textContent).not.toContain('Checking the key');
      http.expectOne({ url: URL, method: 'POST' }).flush({ checked: false });
      listed(EMPTY);fixture.detectChanges();
      expect(host.querySelector('#saved-keys-notice')!.textContent).toContain('saved this key for Z.ai without checking it');
    });

    it('lists a key for a server that is gone without its ID, to remove only (ADR-0042 §4)', () => {
      const id = 'custom-0123456789abcdef012345678';
      const { fixture, host, click } = open({ ...EMPTY, keys: [{ ...KEY, providerId: id, providerName: id }] });
      expect(host.querySelector('#saved-keys-list strong')!.textContent).toBe('A server that is no longer offered');
      expect(host.querySelector('.saved-key-replace')).toBeNull();
      click('.saved-key-remove');
      expect(host.querySelector('#saved-key-remove-question')!.textContent).toContain('no longer offered? Keynest can’t use this key any more.');
      click('#saved-key-remove-confirm');
      http.expectOne(`${URL}/${id}/remove`).flush({ removed: true });
      listed(EMPTY);fixture.detectChanges();
      expect(host.querySelector('#saved-keys-notice')!.textContent).toContain('also revoke it on that server.');
      expect(host.textContent).not.toContain(id);
    });

    it('starts with a key that can be used, not with one for a server that is gone or that now needs none (ADR-0042 §4)', () => {
      const gone = { ...KEY, providerId: 'custom-0123456789abcdef012345678', providerName: 'custom-0123456789abcdef012345678' };
      open({ ...EMPTY, keys: [gone, KEY] });
      const ai = TestBed.inject(AiProviders);
      ai.check();http.expectOne('/api/v1/account/password-policy').flush({ aiProviders: [BOTH[0], { ...BOTH[1], needsKey: false }] });
      expect(ai.chosen()?.id).toBe('gemini');
      expect(TestBed.inject(SavedAiKeys).forChosen()).toBeNull();
    });

    it('names the company to check a refused key at', () => {
      const refused = { ...KEY, refusedAt: '2026-12-31T11:00:00Z' };
      const { host } = open({ ...EMPTY, keys: [refused, { ...refused, providerId: 'anthropic', providerName: 'Anthropic Claude' }, { ...refused, providerId: 'openai', providerName: 'OpenAI' }] });
      const texts = Array.from(host.querySelectorAll('.saved-key-refused'), (line) => line.textContent);
      expect(texts.map((text) => text!.split('check it at ')[1])).toEqual(['Google.', 'Anthropic.', 'OpenAI.']);
    });

    it('starts the AI forms with no provider once turning two-step sign-in off deleted the keys, or when none can be used', () => {
      open({ ...EMPTY, keys: [KEY] });
      const ai = TestBed.inject(AiProviders);
      ai.check();http.expectOne('/api/v1/account/password-policy').flush({ aiProviders: BOTH });
      expect(ai.chosen()?.id).toBe('gemini');
      TestBed.inject(SavedAiKeys).deleted();
      expect(ai.chosen()).toBeNull();
      listed({ ...EMPTY, secondFactor: false, available: false, keys: [KEY, { ...KEY, providerId: 'openai', providerName: 'OpenAI' }] });
      TestBed.inject(SavedAiKeys).remove('openai').subscribe();
      http.expectOne(`${URL}/openai/remove`).flush({ removed: true });
      expect(ai.chosen()).toBeNull(); // the key that is left can't be used while the switch is off
      listed({ ...EMPTY, available: false, keys: [KEY] });
    });

    it('shows a refusal, the last use and about how many uses, and since when', () => {
      const { host } = open({ ...EMPTY, uses: 3, usesSince: new Date(Date.now() - 2 * 86_400_000).toISOString(),
        keys: [{ ...KEY, lastUsedAt: '2026-12-31T11:00:00Z', refusedAt: '2026-12-31T12:00:00Z' }] });
      expect(host.textContent).toContain('Google Gemini refused this key on');
      expect(host.textContent).toContain('Last used on');
      expect(host.textContent).toMatch(/used about 3 times since /);
    });

    it('drops anything malformed the server might send', () => {
      const { host } = open({ available: 'yes', secondFactor: 1, providers: 'x', uses: 'many', keys: [{ providerId: '<b>', providerName: 'X', savedAt: '' }, null] });
      expect(host.querySelector('#saved-keys-list')).toBeNull();
    });
  });

  describe('using a saved key', () => {
    let saved: SavedAiKeys;
    let sent: number;
    const FAIL = '/api/v1/ai/policy/explain';
    const use = () => {
      const seen: { value?: unknown; error?: { error?: { error?: string } }; done?: boolean } = {};
      saved.use(() => { sent++;return TestBed.inject(SavedAiKeys)['http'].post(FAIL, {}); })
        .subscribe({ next: value => { seen.value = value; }, error: error => { seen.error = error; }, complete: () => { seen.done = true; } });
      return seen;
    };
    function start(confirmation: object | null) {
      sent = 0;saved = TestBed.inject(SavedAiKeys);saved.loadForUse();
      listed({ ...EMPTY, keys: [KEY], confirmation });
    }

    it('asks once, then goes on with the same request, and doesn’t ask again', () => {
      start(null);answers = [PROVEN];
      const first = use();
      listed({ ...EMPTY, keys: [KEY] }); // read once more before asking
      expect(ask.mock.calls[0][1].data).toBe('use');
      http.expectOne(FAIL).flush({ ok: true });expect(first.value).toEqual({ ok: true });
      use();http.expectOne(FAIL).flush({ ok: true });
      expect(ask).toHaveBeenCalledTimes(1);
    });

    it('sends nothing and ends quietly when the owner closes the question', () => {
      start(null);answers = [undefined];
      const seen = use();
      listed({ ...EMPTY, keys: [KEY] });
      expect(seen).toEqual({ done: true });expect(sent).toBe(0);
    });

    it('doesn’t ask when another tab confirmed this session meanwhile', () => {
      start(null);
      const seen = use();
      listed({ ...EMPTY, keys: [KEY], confirmation: PROVEN });
      http.expectOne(FAIL).flush({ ok: true });
      expect(seen.value).toEqual({ ok: true });expect(ask).not.toHaveBeenCalled();
    });

    it('ignores a second press while the question is on its way or open', () => {
      start(null);answers = [PROVEN];
      const first = use();
      expect(use()).toEqual({ done: true });
      listed({ ...EMPTY, keys: [KEY] });
      http.expectOne(FAIL).flush({ ok: true });expect(first.value).toEqual({ ok: true });
      expect(ask).toHaveBeenCalledTimes(1);
    });

    it('takes the question away with the page that asked, and can ask again', () => {
      start(null);held = new Subject();
      const page = saved.use(() => { sent++;return of(1); }).subscribe();
      listed({ ...EMPTY, keys: [KEY] });
      expect(saved.asking()).toBe(true);expect(use()).toEqual({ done: true });
      page.unsubscribe();
      expect(closed).toHaveBeenCalled();expect(saved.asking()).toBe(false);expect(sent).toBe(0);
    });

    it('asks when the confirmation ran out here or at the server, and at most twice', () => {
      start({ until: '2020-01-01T00:00:00Z', usesLeft: 5, saveUntil: null });answers = [PROVEN, PROVEN];
      const result = use();
      listed({ ...EMPTY, keys: [KEY] });
      http.expectOne(FAIL).flush({ error: 'AI_KEY_CONFIRMATION_REQUIRED' }, { status: 403, statusText: 'Forbidden' });
      http.expectOne(FAIL).flush({ error: 'AI_KEY_CONFIRMATION_REQUIRED' }, { status: 403, statusText: 'Forbidden' });
      expect(ask).toHaveBeenCalledTimes(2);expect(result.error?.error?.error).toBe('AI_KEY_CONFIRMATION_REQUIRED');
    });

    it('never opens a second question while another request is asking', () => {
      start(PROVEN);held = new Subject();
      const late = use();
      const request = http.expectOne(FAIL);
      saved['confirmation'] = null; // as after new recovery codes, which end the confirmation
      const page = saved.save('gemini', () => SECRET).subscribe();
      expect(ask).toHaveBeenCalledTimes(1);
      request.flush({ error: 'AI_KEY_CONFIRMATION_REQUIRED' }, { status: 403, statusText: 'Forbidden' });
      expect(ask).toHaveBeenCalledTimes(1);expect(saved.asking()).toBe(true);
      expect(late.error?.error?.error).toBe('AI_KEY_CONFIRMATION_REQUIRED');
      page.unsubscribe();
    });

    it('drops an answer that arrives after the session changed', () => {
      start(PROVEN);saved.load();
      const late = http.expectOne({ url: URL, method: 'GET' });
      TestBed.inject(AuthService).setBrowserSession('other@example.invalid', 'other-csrf');
      late.flush({ ...EMPTY, keys: [KEY, { ...KEY, providerId: 'openai', providerName: 'OpenAI' }] });
      expect(saved.keys()).toHaveLength(1);
    });

    it('forgets everything when another session starts', () => {
      start(PROVEN);
      expect(saved.keys()).toHaveLength(1);
      TestBed.inject(AuthService).setBrowserSession('other@example.invalid', 'other-csrf');
      saved.load();
      expect(saved.keys()).toEqual([]);expect(saved.loaded()).toBe(false);
      listed(EMPTY);
    });
  });
});
