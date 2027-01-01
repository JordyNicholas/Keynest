import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { ComponentFixture, TestBed } from '@angular/core/testing';
import { provideRouter } from '@angular/router';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL, SESSION_TRANSPORT } from '../../injectionTokens';
import { BreachCheckPageComponent } from './breach-check.component';
import { BreachReport, CleanedNotice } from './breach-check';

const SETTINGS = '/api/v1/account/password-policy';
const CLEAN = '/api/v1/ai/breach/clean';
const READ = '/api/v1/ai/breach/read';
const SEARCH = '/api/v1/vault/breach-check';
const KEYS = '/api/v1/account/ai-keys';
const openai = { id: 'openai', name: 'OpenAI' };
const gemini = { id: 'gemini', name: 'Google Gemini' };
const removed = { links: 1, emails: 1, usernames: 0, numbers: 0, codes: 0, names: 0 };
const cleanedNotice: CleanedNotice = { text: 'Acme Travel was breached on May 3, 2026. See [link] or write to [email].', unreadItems: 0, sendLimit: 12000, removed };
const exposed = { passwords: 'EXPOSED', paymentDetails: 'NOT_SAID', idNumbers: 'NOT_SAID', contactDetails: 'NOT_SAID' };
const found = { sent: true, found: true, sites: ['acme.example'], companies: ['Acme Travel'], lastDay: '2026-05-03', precision: 'DAY', exposed };
const id = (n: number) => `00000000-0000-0000-0000-00000000000${n}`;

/** Synthetic report: labels, IDs and dates only, as the API returns. */
const report: BreachReport = {
  searched: { sites: ['acme.example'], companies: ['Acme Travel'], lastDay: '2026-05-03' },
  affected: [
    { id: id(1), label: 'Trips', username: 'sam', kind: 'login', match: 'SITE', status: 'CHANGE', lastChangedAt: null, addedAt: '2026-01-02T12:00:00Z',
      changePasswordUrl: 'https://acme.example/.well-known/change-password', sharedWith: [{ id: id(2), label: 'Forum', changePasswordUrl: null }] },
    { id: id(3), label: 'Acme Travel app', kind: 'login', match: 'NAME', status: 'CHANGED_SINCE', lastChangedAt: '2026-06-07T12:00:00Z', addedAt: '2026-01-02T12:00:00Z', sharedWith: [] },
  ],
  uncheckedCount: 1, notComparedCount: 2,
};

describe('Breach check page (ADR-0045)', () => {
  let fixture: ComponentFixture<BreachCheckPageComponent>;
  let http: HttpTestingController;
  let auth: AuthService;
  let host: HTMLElement;
  const find = <T extends HTMLElement>(selector: string) => host.querySelector<T>(selector)!;
  const text = () => host.textContent!.replace(/\s+/g, ' ');
  const alert = () => host.querySelector('[role=alert]')?.textContent ?? '';
  const press = (selector: string) => { find<HTMLButtonElement>(selector).click();fixture.detectChanges(); };
  const search = () => { find<HTMLFormElement>('#breach-search').dispatchEvent(new Event('submit', { cancelable: true }));fixture.detectChanges(); };
  const edit = (value: string) => {
    const box = find<HTMLTextAreaElement>('#breach-send');
    box.value = value;
    box.dispatchEvent(new Event('input'));
    fixture.detectChanges();
  };

  function start(settings: object): void {
    fixture = TestBed.createComponent(BreachCheckPageComponent);
    host = fixture.nativeElement;
    fixture.detectChanges();
    http.expectOne(SETTINGS).flush({ id: 'keynest.default.v1', ...settings });
    fixture.detectChanges();
  }
  function offered(...aiProviders: object[]): void { start({ aiBreachHelper: true, aiProviders }); }
  function paste(value: string, answer: object = cleanedNotice): void {
    find<HTMLTextAreaElement>('#breach-paste').value = value;
    press('#breach-clean');
    const request = http.expectOne(CLEAN);
    expect(request.request.body).toEqual({ text: value });
    request.flush(answer);
    fixture.detectChanges();
  }

  describe('with a key for one request', () => {
    beforeEach(() => {
      sessionStorage.clear();sessionStorage.setItem('keynest.token', 'session-token');
      TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
        { provide: API_BASE_URL, useValue: '/api/v1' }] });
      http = TestBed.inject(HttpTestingController);auth = TestBed.inject(AuthService);
    });
    afterEach(() => { fixture.destroy();http.verify();auth.clearSession(); });

    it('offers only the search when the operator has not turned the AI part on', () => {
      start({ aiBreachHelper: false, aiRulesSuggest: true, aiProviders: [openai] });
      expect(host.querySelector('textarea')).toBeNull();
      expect(text()).not.toContain('AI');
      expect(find('#breach-search')).not.toBeNull();
      expect(text()).toContain('Fake breach emails are common');
    });

    it('sends the paste only to Keynest, shows what is left, and sends exactly the text in the box', () => {
      offered(openai);
      paste('Acme Travel was breached. Write to help@acme.example.');
      expect(host.querySelector('#breach-paste')).toBeNull();
      expect(find<HTMLTextAreaElement>('#breach-send').value).toBe(cleanedNotice.text);
      expect(text()).toContain('Taken out: 1 link, 1 email address.');
      expect(text()).toContain('It can tell OpenAI that you have an account with this company.');
      http.expectNone(READ);

      edit('Acme Travel was breached on May 3, 2026.\n\n\n');
      find<HTMLInputElement>('input[name=aiKey]').value = 'synthetic-provider-key';
      press('#breach-read');
      const request = http.expectOne(READ);
      expect(request.request.body).toEqual({ providerId: 'openai', text: 'Acme Travel was breached on May 3, 2026.' });
      expect(request.request.headers.get('X-Keynest-AI-Key')).toBe('synthetic-provider-key');
      expect(request.request.headers.get('Authorization')).toBe('Bearer session-token');
      expect(find<HTMLInputElement>('input[name=aiKey]').value).toBe('');
      expect(text()).toContain('Asking OpenAI…');
      request.flush(found);
      fixture.detectChanges();

      // What was read fills the form. Only the owner's press searches.
      expect(find<HTMLInputElement>('input[name=sites]').value).toBe('acme.example');
      expect(find<HTMLInputElement>('input[name=companies]').value).toBe('Acme Travel');
      expect(find<HTMLInputElement>('input[name=lastDay]').value).toBe('2026-05-03');
      expect(text()).toContain('OpenAI filled these in from the email.');
      expect(text()).toContain('The email says passwords were exposed.');
      http.expectNone(SEARCH);
      search();
      const sent = http.expectOne(SEARCH);
      expect(sent.request.body).toEqual(report.searched);
      sent.flush(report);
    });

    it('fills in a name with a comma as one name, and a day no later than today', () => {
      offered(openai);
      paste('Acme, Inc. was breached.');
      find<HTMLInputElement>('input[name=aiKey]').value = 'synthetic-provider-key';
      press('#breach-read');
      http.expectOne(READ).flush({ ...found, sites: [], companies: ['Acme, Inc.'], lastDay: '2999-12-31', precision: 'YEAR' });
      fixture.detectChanges();
      expect(find<HTMLInputElement>('input[name=companies]').value).toBe('Acme Inc.');
      search();
      const sent = http.expectOne(SEARCH);
      expect(sent.request.body.companies).toEqual(['Acme Inc.']);
      expect(sent.request.body.lastDay < '2999-12-31').toBe(true);
    });

    it('sends nothing on and shows the text again when an edit brought something back', () => {
      offered(openai);
      paste('Acme Travel was breached.');
      edit('Write to help@acme.example');
      find<HTMLInputElement>('input[name=aiKey]').value = 'synthetic-provider-key';
      press('#breach-read');
      http.expectOne(READ).flush({ sent: false, found: false, cleaned: { ...cleanedNotice, text: 'Write to [email]' } });
      fixture.detectChanges();
      expect(alert()).toContain('Nothing was sent.');
      expect(find<HTMLTextAreaElement>('#breach-send').value).toBe('Write to [email]');
      expect(find<HTMLInputElement>('input[name=sites]').value).toBe('');
    });

    it('chooses no provider for the owner, and drops a key typed for another one', () => {
      offered(openai, gemini);
      paste('Acme Travel was breached.');
      expect(host.querySelector('input[name=aiKey]')).toBeNull();
      press('#breach-read');
      expect(alert()).toBe('Choose an AI provider first.');
      const choose = (provider: string) => {
        const select = find<HTMLSelectElement>('select[name=aiProvider]');
        select.value = provider;
        select.dispatchEvent(new Event('change'));
        fixture.detectChanges();
      };
      choose('openai');
      find<HTMLInputElement>('input[name=aiKey]').value = 'typed-for-openai';
      choose('gemini');
      expect(find<HTMLInputElement>('input[name=aiKey]').value).toBe('');
      press('#breach-read');
      expect(alert()).toBe('Enter the Google Gemini API key without spaces.');
      http.expectNone(READ);
    });

    it('asks for text, a shorter text and what it could not check before sending', () => {
      offered(openai);
      press('#breach-clean');
      expect(alert()).toBe('Paste the email first.');
      paste('Acme Travel was breached.', { ...cleanedNotice, unreadItems: 1, sendLimit: 20 });
      expect(text()).toContain('Keynest couldn’t open 1 saved item');
      expect(text()).toContain('Shorten it to 20');
      expect(find<HTMLButtonElement>('#breach-read').disabled).toBe(true);
      edit('Acme was breached.');
      expect(find<HTMLButtonElement>('#breach-read').disabled).toBe(false);
      edit('  ');
      press('#breach-read');
      expect(alert()).toBe('There is no text left to send.');
      press('#breach-again');
      expect(find<HTMLTextAreaElement>('#breach-paste').value).toBe('');
      expect(host.querySelector('#breach-send')).toBeNull();
    });

    it('opens what will be sent at its first line, and sends that text letter for letter when it is not edited', async () => {
      // The start is what the server answers in AiBreachNoticeIntegrationTest for a made-up email.
      const long = { ...cleanedNotice, text: 'Dear [name],\n\nFernhollow was breached on March 19, 2026.\n'
        + 'Your account [username] ([email], [number]) was affected.\nChange it: [link]\n\n' + 'Fernhollow was breached.\n'.repeat(80) + 'Last line' };
      offered(openai);
      paste('Acme Travel was breached.', long);
      await fixture.whenStable();
      const box = find<HTMLTextAreaElement>('#breach-send');
      expect(document.activeElement).toBe(box);
      expect([box.selectionStart, box.selectionEnd, box.scrollTop]).toEqual([0, 0, 0]);
      expect(box.scrollHeight).toBeGreaterThan(box.clientHeight);
      const shown = box.value;
      expect(shown).toBe(long.text);

      find<HTMLInputElement>('input[name=aiKey]').value = 'synthetic-provider-key';
      press('#breach-read');
      expect(http.expectOne(READ).request.body.text).toBe(shown);
    });

    it('sends the text without a key to a server that needs none, and says where it runs (ADR-0042 §4)', () => {
      const own = { id: 'custom-0123456789abcdef012345678', name: 'Home computer', model: 'm', needsKey: false, ownServer: 'private' };
      offered(own);
      paste('Acme Travel was breached.');
      expect(host.querySelector('input[name=aiKey]')).toBeNull();
      expect(text()).toContain('set up this server, on a private network.');
      expect(text()).toContain('Nobody has tested reading breach emails on a server like this one yet');
      expect(text()).toContain('Only the text in the box goes to Home computer. Whoever runs it can see that you have an account with this company. Nothing from your Vault');
      press('#breach-read');
      const request = http.expectOne(READ);
      expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
      expect(request.request.body).toEqual({ providerId: own.id, text: cleanedNotice.text });
      request.flush(found);
      fixture.detectChanges();
      expect(text()).toContain('Home computer filled these in from the email.');
    });

    it('drops a typed key when the owner switches to a server that needs none', () => {
      const own = { id: 'custom-0123456789abcdef012345678', name: 'Home computer', model: 'm', needsKey: false, ownServer: 'private' };
      offered(openai, own);
      paste('Acme Travel was breached.');
      const select = find<HTMLSelectElement>('select[name=aiProvider]');
      const choose = (value: string) => { select.value = value;select.dispatchEvent(new Event('change'));fixture.detectChanges(); };
      choose('openai');
      find<HTMLInputElement>('input[name=aiKey]').value = 'typed-for-openai';
      choose(own.id);
      press('#breach-read');
      const request = http.expectOne(READ);
      expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
      expect(request.request.body).toEqual({ providerId: own.id, text: cleanedNotice.text });
    });

    it('says why nothing was filled in and puts failures in plain words', () => {
      offered(openai);
      paste('Acme Travel was breached.');
      const ask = () => { find<HTMLInputElement>('input[name=aiKey]').value = 'synthetic-provider-key';press('#breach-read');return http.expectOne(READ); };
      ask().flush({ sent: true, found: false, reason: 'NO_COMPANY' });
      fixture.detectChanges();
      expect(alert()).toContain('OpenAI found no company');
      ask().flush({ error: 'AI_PROVIDER_AUTH_FAILED' }, { status: 502, statusText: 'Bad Gateway' });
      fixture.detectChanges();
      expect(alert()).toContain('OpenAI did not accept this key.');
      expect(find<HTMLTextAreaElement>('#breach-send').value).toBe(cleanedNotice.text);
    });

    it('lists the logins with what to do, and links only to Keynest’s own addresses', () => {
      start({});
      find<HTMLInputElement>('input[name=sites]').value = 'acme.example';
      search();
      http.expectOne(SEARCH).flush(report);
      fixture.detectChanges();
      expect(find('#breach-result').textContent).toBe('2 saved items found');
      expect(text()).toContain('Searched for acme.example, “Acme Travel”, with May 3, 2026 as the last day.');
      const site = find('[data-match=SITE]');
      expect(site.textContent).toContain('Trips');
      expect(site.textContent).toContain('Change this password.');
      expect(site.querySelector('a.change-password-link')?.getAttribute('href')).toBe('https://acme.example/.well-known/change-password');
      expect(Array.from(site.querySelectorAll('a:not(.change-password-link)'), (link) => link.getAttribute('href')))
        .toEqual([`/vault/rotate/${id(1)}`, `/vault/rotate/${id(2)}`]);
      const name = find('[data-match=NAME]');
      expect(text()).toContain('Only the name matches.');
      expect(name.textContent).toContain('after the breach');
      expect(name.querySelector('a')).toBeNull();
      expect(text()).toContain('Keynest couldn’t read 1 item');
      expect(text()).toContain('Keynest couldn’t open 2 items to look for a shared password');
    });

    it('says what no match means, and why a search failed', () => {
      start({});
      search();
      expect(alert()).toBe('Enter the website or the company first.');
      find<HTMLInputElement>('input[name=companies]').value = 'Acme';
      search();
      http.expectOne(SEARCH).flush({ searched: { sites: [], companies: ['Acme'], lastDay: null }, affected: [], uncheckedCount: 0, notComparedCount: 0 });
      fixture.detectChanges();
      expect(find('#breach-result').textContent).toBe('No saved item found');
      expect(text()).toContain('This doesn’t mean that you have no account there.');
      search();
      expect(host.querySelector('#breach-result')).toBeNull();
      http.expectOne(SEARCH).flush({ code: 'VAULT_HEALTH_BUSY' }, { status: 429, statusText: 'Too Many Requests' });
      fixture.detectChanges();
      expect(alert()).toContain('already running');
    });

    it('drops the text, the answer and the results when the session ends', () => {
      offered(openai);
      paste('Acme Travel was breached.');
      find<HTMLInputElement>('input[name=sites]').value = 'acme.example';
      search();
      http.expectOne(SEARCH).flush(report);
      fixture.detectChanges();
      auth.clearSession();
      fixture.detectChanges();
      expect(text()).not.toContain('Trips');
      expect(host.querySelector('#breach-send')).toBeNull();
      expect(find<HTMLInputElement>('input[name=sites]').value).toBe('');
    });
  });

  describe('with a saved key (ADR-0041 §9)', () => {
    const key = { providerId: 'gemini', providerName: 'Google Gemini', savedAt: '2026-12-31T10:00:00Z', lastUsedAt: null, refusedAt: null };
    const listing = { available: true, secondFactor: true, providers: [], keys: [key], uses: 0,
      confirmation: { until: '2999-01-01T00:00:00Z', usesLeft: 50, saveUntil: null } };
    beforeEach(() => {
      TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting(), provideRouter([]),
        { provide: API_BASE_URL, useValue: '/api/v1' }, { provide: SESSION_TRANSPORT, useValue: 'browser-cookie' }] });
      auth = TestBed.inject(AuthService);
      auth.setBrowserSession('synthetic@example.test', 'session-csrf');
      http = TestBed.inject(HttpTestingController);
    });
    afterEach(() => { fixture.destroy();http.verify();auth.clearSession(); });

    it('locks the text while Keynest checks the saved key, so what is shown is what goes', () => {
      offered(gemini);
      http.expectOne(KEYS).flush({ ...listing, confirmation: null });
      fixture.detectChanges();
      paste('Acme Travel was breached.');
      press('#breach-read');
      expect(find<HTMLTextAreaElement>('#breach-send').disabled).toBe(true);
      http.expectOne(KEYS).flush(listing);
      fixture.detectChanges();
      expect(http.expectOne(READ).request.body.text).toBe(find<HTMLTextAreaElement>('#breach-send').value);
    });

    it('uses it without sending a key, and lets the owner give another once', () => {
      offered(gemini);
      http.expectOne(KEYS).flush(listing);
      fixture.detectChanges();
      paste('Acme Travel was breached.');
      expect(host.querySelector('input[name=aiKey]')).toBeNull();
      expect(text()).toContain('Using your saved Google Gemini key.');
      press('#breach-read');
      const request = http.expectOne(READ);
      expect(request.request.body).toEqual({ providerId: 'gemini', text: cleanedNotice.text, savedKey: true });
      expect(request.request.headers.has('X-Keynest-AI-Key')).toBe(false);
      request.flush({ sent: true, found: false, reason: 'NO_NOTICE' });
      fixture.detectChanges();
      expect(alert()).toContain('didn’t read this as a breach email');
      press('.use-another-key');
      expect(host.querySelector('input[name=aiKey]')).not.toBeNull();
      press('#breach-use-saved-key');
      expect(host.querySelector('input[name=aiKey]')).toBeNull();
    });
  });
});
