import { HttpErrorResponse, HttpHeaders, provideHttpClient } from '@angular/common/http';
import { HttpClient } from '@angular/common/http';
import { HttpTestingController, provideHttpClientTesting } from '@angular/common/http/testing';
import { TestBed } from '@angular/core/testing';
import { API_READINESS_DELAYS_MS, API_READINESS_MAX_WAIT_MS, apiStarting, untilApiReady } from './api-wake';

const HTML = '<!doctype html><title>Service waking up</title>';

describe('API starting detection (#467)', () => {
  const failure = (status: number, error: unknown) => new HttpErrorResponse({ status, error, headers: new HttpHeaders() });

  it('treats a host page in place of the API as not reached', () => {
    expect(apiStarting(failure(503, HTML))).toBe('not-reached');
    expect(apiStarting(failure(503, null))).toBe('not-reached');
    // A 2xx page that is not JSON fails to parse; Angular reports it with the page's status.
    expect(apiStarting(failure(200, { error: new SyntaxError('Unexpected token'), text: HTML }))).toBe('not-reached');
  });

  it('treats a gateway that gave up as possibly reached', () => {
    expect(apiStarting(failure(502, HTML))).toBe('maybe-reached');
    expect(apiStarting(failure(504, ''))).toBe('maybe-reached');
  });

  it('leaves the API\'s own JSON answers, network errors and timeouts alone', () => {
    expect(apiStarting(failure(503, { error: 'PASSWORD_OPERATIONS_BUSY' }))).toBeNull();
    expect(apiStarting(failure(502, {}))).toBeNull();
    for (const status of [0, 400, 401, 403, 404, 409, 429, 500]) expect(apiStarting(failure(status, HTML))).toBeNull();
    expect(apiStarting(new Error('Timeout has occurred'))).toBeNull();
    expect(apiStarting(undefined)).toBeNull();
  });

  describe('readiness wait', () => {
    beforeEach(() => TestBed.configureTestingModule({ providers: [provideHttpClient(), provideHttpClientTesting()] }));
    afterEach(() => TestBed.inject(HttpTestingController).verify());

    it('probes the public health check with backoff until the API answers with its own JSON', async () => {
      vi.useFakeTimers();
      const http = TestBed.inject(HttpTestingController);
      const results: boolean[] = [];
      untilApiReady(TestBed.inject(HttpClient), '/api/v1').subscribe(ready => results.push(ready));
      http.expectNone('/api/v1/tools/health');
      await vi.advanceTimersByTimeAsync(1000);
      const first = http.expectOne('/api/v1/tools/health');
      expect(first.request.method).toBe('GET');
      expect(first.request.headers.has('Authorization')).toBe(false);
      first.flush(HTML, { status: 503, statusText: 'Service Unavailable' });
      await vi.advanceTimersByTimeAsync(1999);http.expectNone('/api/v1/tools/health');await vi.advanceTimersByTimeAsync(1);
      http.expectOne('/api/v1/tools/health').flush(HTML);
      await vi.advanceTimersByTimeAsync(4000);
      http.expectOne('/api/v1/tools/health').flush({ status: 'ok', product: 'keynest-manager-api', policyId: 'default' });
      expect(results).toEqual([true]);
    });

    it('gives up after its bounded probes and stops when unsubscribed', async () => {
      vi.useFakeTimers();
      const http = TestBed.inject(HttpTestingController);
      const results: boolean[] = [];
      untilApiReady(TestBed.inject(HttpClient), '/api/v1').subscribe(ready => results.push(ready));
      for (const delay of API_READINESS_DELAYS_MS) {
        await vi.advanceTimersByTimeAsync(delay);
        http.expectOne('/api/v1/tools/health').error(new ProgressEvent('error'), { status: 0, statusText: 'Offline' });
      }
      expect(results).toEqual([false]);
      expect(API_READINESS_DELAYS_MS.reduce((sum, delay) => sum + delay, 0)).toBeLessThan(API_READINESS_MAX_WAIT_MS);
      const stopped = untilApiReady(TestBed.inject(HttpClient), '/api/v1').subscribe();
      await vi.advanceTimersByTimeAsync(1000);const probe = http.expectOne('/api/v1/tools/health');
      stopped.unsubscribe();expect(probe.cancelled).toBe(true);
      await vi.advanceTimersByTimeAsync(60000);http.expectNone('/api/v1/tools/health');
    });

    it('ends the whole wait at its hard limit when probes hang', async () => {
      vi.useFakeTimers();
      const http = TestBed.inject(HttpTestingController);
      const results: boolean[] = [];
      untilApiReady(TestBed.inject(HttpClient), '/api/v1').subscribe(ready => results.push(ready));
      await vi.advanceTimersByTimeAsync(API_READINESS_MAX_WAIT_MS - 1);expect(results).toEqual([]);
      await vi.advanceTimersByTimeAsync(1);expect(results).toEqual([false]);
      // Each hanging probe timed out after 5 s and was cancelled before the next one started.
      const hung = http.match('/api/v1/tools/health');
      expect(hung.length).toBe(11);expect(hung.every(request => request.cancelled)).toBe(true);
      await vi.advanceTimersByTimeAsync(60000);http.expectNone('/api/v1/tools/health');
    });
  });
});
