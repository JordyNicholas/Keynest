import { TestBed } from '@angular/core/testing';
import { REVEALED_GENERATIONS_KEY, RevealedGenerations } from './revealed-generations';

const first = '00000000-0000-0000-0000-00000000000a';
const second = '00000000-0000-0000-0000-00000000000b';

describe('Browser check of revealed generations (ADR-0025 §3)', () => {
  let store: RevealedGenerations;
  beforeEach(() => { localStorage.clear();store = TestBed.inject(RevealedGenerations); });
  afterEach(() => localStorage.clear());
  const stored = () => JSON.parse(localStorage.getItem(REVEALED_GENERATIONS_KEY) ?? 'null') as unknown;

  it('keeps the highest revealed generation and reports a lower one without repairing it', () => {
    expect(store.check(first, 1)).toBe('recorded');
    expect(store.check(first, 3)).toBe('recorded');
    expect(store.check(first, 3)).toBe('recorded');
    expect(store.check(first, 2)).toBe('older');
    expect(store.check(first, 1)).toBe('older');
    expect(stored()).toEqual({ [first]: 3 });
  });

  it('stores only item IDs and generations', () => {
    store.check(first, 2);store.check(second.toUpperCase(), 7);
    expect(Object.keys(localStorage)).toEqual([REVEALED_GENERATIONS_KEY]);
    expect(stored()).toEqual({ [first]: 2, [second]: 7 });
    expect(localStorage.getItem(REVEALED_GENERATIONS_KEY)).toMatch(/^\{("[0-9a-f-]{36}":[0-9]+,?)+\}$/);
  });

  it('checks nothing for a reveal without an authenticated generation', () => {
    for (const generation of [undefined, null, 0, -1, 1.5, '4', Number.MAX_SAFE_INTEGER + 1, Number.NaN]) {
      expect(store.check(first, generation)).toBe('unchecked');
    }
    expect(store.check('not-an-item', 2)).toBe('unchecked');
    expect(localStorage.getItem(REVEALED_GENERATIONS_KEY)).toBeNull();
  });

  it('counts a reveal without a generation as older once the browser holds a record for the item', () => {
    store.check(first, 3);
    expect(store.check(first, null)).toBe('older');
    expect(store.check(first, undefined)).toBe('older');
    expect(store.check(second, null)).toBe('unchecked');
    expect(stored()).toEqual({ [first]: 3 });
  });

  it('lowers a record only when the owner accepts the older version', () => {
    store.check(first, 5);store.check(second, 2);
    store.accept(first, 2);expect(store.check(first, 2)).toBe('recorded');expect(store.check(first, 1)).toBe('older');
    store.accept(second, null);expect(store.check(second, null)).toBe('unchecked');
    expect(stored()).toEqual({ [first]: 2 });
    store.accept('not-an-item', 1);expect(stored()).toEqual({ [first]: 2 });
  });

  it('ignores malformed or planted entries instead of failing the reveal', () => {
    localStorage.setItem(REVEALED_GENERATIONS_KEY, '{not json');
    expect(store.check(first, 2)).toBe('recorded');
    localStorage.setItem(REVEALED_GENERATIONS_KEY, JSON.stringify({ [first]: 'nine', label: 'Example', [second]: 4 }));
    expect(store.check(first, 1)).toBe('recorded');
    expect(store.check(second, 3)).toBe('older');
    expect(stored()).toEqual({ [first]: 1, [second]: 4 });
    // Two spellings of one item keep the higher value.
    localStorage.setItem(REVEALED_GENERATIONS_KEY, JSON.stringify({ [second.toUpperCase()]: 9, [second]: 4 }));
    expect(store.check(second, 5)).toBe('older');
  });

  it('forgets items the owner deleted, so a later restore at generation 1 is not flagged', () => {
    store.check(first, 5);store.check(second, 2);
    store.forget([first.toUpperCase()]);
    expect(stored()).toEqual({ [second]: 2 });
    expect(store.check(first, 1)).toBe('recorded');
    store.forget([first, second]);
    expect(localStorage.getItem(REVEALED_GENERATIONS_KEY)).toBeNull();
  });

  it('keeps working when storage refuses writes', () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('QuotaExceededError'); });
    expect(store.check(first, 2)).toBe('recorded');
    expect(localStorage.getItem(REVEALED_GENERATIONS_KEY)).toBeNull();
  });
});
