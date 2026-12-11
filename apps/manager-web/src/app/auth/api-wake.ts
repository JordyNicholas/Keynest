import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Observable, catchError, map, of, race, switchMap, timeout, timer } from 'rxjs';

/**
 * Recognising an API that is starting or waking up behind a proxy (#467).
 *
 * A free or scaled-to-zero host, or a deploy, answers with its own page while the API process starts: a non-JSON
 * 503, 502 or 504, or a non-JSON page served as 200. The API itself always answers with JSON, so a JSON answer, a
 * network error (status 0) or a timeout is never treated as "starting" here.
 *
 * - `not-reached`: the host answered in the API's place, so the request most likely never reached the API (a non-JSON
 *   503 or a non-JSON 2xx page). A proxy that resets the connection after forwarding can also answer 503; a resend
 *   then counts twice with the rate limiter and failure budgets, which is stricter, never looser.
 * - `maybe-reached`: a gateway gave up (non-JSON 502 or 504). The API may have received the request, so a
 *   credential-bearing request is never sent again automatically.
 */
export type ApiStarting = 'not-reached' | 'maybe-reached';

export function apiStarting(failure: unknown): ApiStarting | null {
  if (!(failure instanceof HttpErrorResponse)) return null;
  const { status, error } = failure;
  if (status >= 200 && status < 300) return 'not-reached';
  if (status !== 502 && status !== 503 && status !== 504) return null;
  // An unparsable body stays a string; an empty one is null. A JSON object is the API's own answer.
  if (error !== null && typeof error === 'object') return null;
  return status === 503 ? 'not-reached' : 'maybe-reached';
}

/** Waits between readiness probes: 92 seconds in all, longer than a free Render instance takes to wake. */
export const API_READINESS_DELAYS_MS: readonly number[] = [1000, 2000, 4000, ...Array<number>(17).fill(5000)];
/** Hard limit on the whole wait, including probes that hang until their own timeout. */
export const API_READINESS_MAX_WAIT_MS = 100_000;
const PROBE_TIMEOUT_MS = 5000;

/**
 * Polls the public, unauthenticated `GET /tools/health` until the API answers with its own JSON, then emits `true`.
 * Emits `false` once every probe has failed or {@link API_READINESS_MAX_WAIT_MS} has passed. Unsubscribing stops it. The probe carries no credential and is not
 * rate limited.
 */
export function untilApiReady(http: HttpClient, api: string,
  delays: readonly number[] = API_READINESS_DELAYS_MS, maxWaitMs = API_READINESS_MAX_WAIT_MS): Observable<boolean> {
  const probe = (index: number): Observable<boolean> => timer(delays[index]).pipe(
    switchMap(() => http.get<unknown>(`${api}/tools/health`).pipe(
      timeout(PROBE_TIMEOUT_MS),
      map(body => (body as { status?: unknown } | null)?.status === 'ok'),
      catchError(() => of(false)))),
    switchMap(ready => ready ? of(true) : index + 1 < delays.length ? probe(index + 1) : of(false)));
  if (!delays.length) return of(false);
  return race(probe(0), timer(maxWaitMs).pipe(map(() => false)));
}

export const API_STARTING_WAIT = 'Manager is starting up. Waiting for it to answer…';
export const API_READY_SIGN_IN_AGAIN =
  'Manager is ready now. Sign in again. The first attempt may have reached it, so it was not repeated automatically.';
export const API_STILL_STARTING =
  'Manager is still starting. Wait a minute and try again. If this continues, check API health.';
