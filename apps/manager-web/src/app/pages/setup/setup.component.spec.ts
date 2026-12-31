import { provideHttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { Router, provideRouter } from '@angular/router';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { SetupComponent } from './setup.component';

describe('First-owner setup page', () => {
  const TOKEN = 'A'.repeat(21) + '_' + 'b'.repeat(21);
  beforeEach(() => {
    sessionStorage.clear();
    TestBed.configureTestingModule({ providers: [provideRouter([]), provideHttpClient(), provideHttpClientTesting(), { provide: API_BASE_URL, useValue: '/api/v1' }] });
  });
  afterEach(() => { TestBed.inject(HttpTestingController).verify(); TestBed.inject(AuthService).clearSession(); });

  function setup(open = true) {
    const fixture = TestBed.createComponent(SetupComponent);
    const http = TestBed.inject(HttpTestingController);
    http.expectOne('/api/v1/auth/bootstrap').flush({ open });
    fixture.detectChanges();
    return { fixture, component: fixture.componentInstance, http, host: fixture.nativeElement as HTMLElement };
  }
  function fill(host: HTMLElement, token: string, email: string, password: string, confirmation = password) {
    host.querySelector<HTMLInputElement>('#setup-token')!.value = token;
    host.querySelector<HTMLInputElement>('#setup-email')!.value = email;
    host.querySelector<HTMLInputElement>('#setup-password')!.value = password;
    host.querySelector<HTMLInputElement>('#setup-confirmation')!.value = confirmation;
  }

  it('shows the closed state without a form when setup is not open', () => {
    const { component, host } = setup(false);
    expect(component.state()).toBe('closed');
    expect(host.querySelector('form')).toBeNull();
    expect(host.textContent).toContain('Setup is not available');
  });

  it('validates locally and never sends a malformed request', () => {
    const { component, host, http } = setup();
    fill(host, 'short', 'owner@example.invalid', 'Synthetic owner password!42');
    component.submit(new Event('submit'));
    expect(component.error()).toContain('43-character');
    fill(host, TOKEN, 'not-an-email', 'Synthetic owner password!42');
    component.submit(new Event('submit'));
    expect(component.error()).toContain('valid email');
    fill(host, TOKEN, 'owner@example.invalid', 'short');
    component.submit(new Event('submit'));
    expect(component.error()).toContain('15');
    fill(host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42', 'Different password value!42');
    component.submit(new Event('submit'));
    expect(component.error()).toContain('matching');
    http.expectNone('/api/v1/auth/bootstrap');
  });

  it('creates the owner once, signs in through the normal login and clears secrets', () => {
    const { component, host, http } = setup();
    const router = TestBed.inject(Router);
    vi.spyOn(router, 'navigateByUrl').mockResolvedValue(true);
    expect(host.querySelector<HTMLInputElement>('#setup-password')!.form!.getAttribute('autocomplete')).toBe('off'); // or Chrome and Edge write a revealed password to their session files
    fill(host, TOKEN, ' Owner@Example.invalid ', 'Synthetic owner password!42');
    component.submit(new Event('submit'));
    component.submit(new Event('submit'));
    expect(host.querySelector<HTMLInputElement>('#setup-token')!.value).toBe('');
    expect(host.querySelector<HTMLInputElement>('#setup-password')!.value).toBe('');
    const create = http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap');
    expect(create.request.body).toEqual({ token: TOKEN, email: 'Owner@Example.invalid', password: 'Synthetic owner password!42' });
    expect(create.request.headers.has('Authorization')).toBe(false);
    create.flush({ code: 'BOOTSTRAP_OWNER_CREATED' }, { status: 201, statusText: 'Created' });
    const login = http.expectOne('/api/v1/auth/login');
    expect(login.request.body).toEqual({ email: 'Owner@Example.invalid', password: 'Synthetic owner password!42' });
    login.flush({ token: 'synthetic-session', email: 'owner@example.invalid' });
    expect(TestBed.inject(AuthService).signedIn()).toBe(true);
    expect(router.navigateByUrl).toHaveBeenCalledWith('/overview');
    expect(component.state()).toBe('done');
  });

  it('keeps the form open for a wrong token and closes on 410', () => {
    const { component, host, http } = setup();
    fill(host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42');
    component.submit(new Event('submit'));
    http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap')
      .flush({ code: 'BOOTSTRAP_TOKEN_INVALID' }, { status: 403, statusText: 'Forbidden' });
    expect(component.state()).toBe('open');
    expect(component.error()).toContain('not valid');
    fill(host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42');
    component.submit(new Event('submit'));
    http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap')
      .flush({ code: 'BOOTSTRAP_CLOSED' }, { status: 410, statusText: 'Gone' });
    expect(component.state()).toBe('closed');
  });

  it('never retries an uncertain outcome and reports a created owner whose sign-in failed', () => {
    const first = setup();
    fill(first.host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42');
    first.component.submit(new Event('submit'));
    first.http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap').flush({}, { status: 502, statusText: 'Bad Gateway' });
    expect(first.component.state()).toBe('done');
    expect(first.component.notice()).toContain('may have completed');
    first.component.submit(new Event('submit'));
    first.http.expectNone(r => r.method === 'POST');

    const second = setup();
    fill(second.host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42');
    second.component.submit(new Event('submit'));
    second.http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap').flush({ code: 'BOOTSTRAP_OWNER_CREATED' }, { status: 201, statusText: 'Created' });
    second.http.expectOne('/api/v1/auth/login').flush({}, { status: 503, statusText: 'Unavailable' });
    expect(second.component.notice()).toContain('was created');
    expect(TestBed.inject(AuthService).signedIn()).toBe(false);
  });
  it('keeps the form usable on definite failures and returns focus to the token field', async () => {
    const { component, host, http, fixture } = setup();
    document.body.appendChild(host);
    for (const [status, code, text] of [[400, 'BOOTSTRAP_INVALID_REQUEST', 'Check the email'], [429, 'RATE_LIMITED', 'Too many'], [503, 'PASSWORD_HASHING_BUSY', 'busy']] as const) {
      fill(host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42');
      component.submit(new Event('submit'));
      expect(host.querySelector<HTMLInputElement>('#setup-confirmation')!.value).toBe('');
      http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap').flush({ code }, { status, statusText: 'Error' });
      fixture.detectChanges();
      await fixture.whenStable();
      expect(component.state()).toBe('open');
      expect(component.error()).toContain(text);
      expect(document.activeElement).toBe(host.querySelector('#setup-token'));
    }
    http.expectNone('/api/v1/auth/login');
    host.remove();
  });

  it('treats a network failure or an unexplained 403 as uncertain and never signs in', () => {
    for (const response of [{ body: new ProgressEvent('error'), status: 0 }, { body: { code: 'OTHER' }, status: 403 }]) {
      const { component, host, http } = setup();
      fill(host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42');
      component.submit(new Event('submit'));
      const create = http.expectOne(r => r.method === 'POST' && r.url === '/api/v1/auth/bootstrap');
      if (response.body instanceof ProgressEvent) create.error(response.body);
      else create.flush(response.body, { status: response.status, statusText: 'Forbidden' });
      expect(component.state()).toBe('done');
      expect(component.notice()).toContain('may have completed');
      http.expectNone('/api/v1/auth/login');
    }
  });

  it('reports an unreachable API and clears secrets when the page is hidden', () => {
    const fixture = TestBed.createComponent(SetupComponent);
    TestBed.inject(HttpTestingController).expectOne('/api/v1/auth/bootstrap').error(new ProgressEvent('error'));
    expect(fixture.componentInstance.state()).toBe('unreachable');
    const { component, host } = setup();
    fill(host, TOKEN, 'owner@example.invalid', 'Synthetic owner password!42');
    component.leave();
    for (const id of ['#setup-token', '#setup-password', '#setup-confirmation'])
      expect(host.querySelector<HTMLInputElement>(id)!.value).toBe('');
  });
});
