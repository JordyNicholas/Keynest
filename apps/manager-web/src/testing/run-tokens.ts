import { signal } from '@angular/core';
import { TestBed } from '@angular/core/testing';
import { RunToken, RunTokens } from '../app/pages/run-tokens/run-tokens';

/** An owner without run tokens, for components that only say how many a step ends; it makes no request. */
export function runTokensStub() {
  return { provide: RunTokens, useValue: { loaded: signal(true), failed: signal(false), load: vi.fn(), tokens: signal<RunToken[]>([]) } };
}

/** Gives the owner behind the stub {@code count} run tokens. */
export function giveRunTokens(count: number): void {
  TestBed.inject(RunTokens).tokens.set(Array.from({ length: count }, (_, index) => ({ id: `token-${index}` }) as RunToken));
}
