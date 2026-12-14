import { TestBed } from '@angular/core/testing';

// Runs before every spec file (angular.json "setupFiles"). The spec files share one browser page.

// Vitest skips the remaining afterEach hooks once one fails, which can leave Angular's own teardown
// unrun. Resetting here keeps one failed test from failing every test after it.
beforeEach(() => TestBed.resetTestingModule());

// Jasmine removed every spy after each test; Vitest keeps them until they are restored.
afterEach(() => vi.restoreAllMocks());

// Tests that move time call vi.useFakeTimers() themselves; real timers come back after each test.
afterEach(() => vi.useRealTimers());
