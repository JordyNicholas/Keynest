import type { Mock } from 'vitest';

export interface StorageWrites {
  /** setItem calls on localStorage. Stubbed by default: nothing is written. */
  readonly local: Mock<(key: string, value: string) => void>;
  /** setItem calls on sessionStorage. Stubbed by default: nothing is written. */
  readonly session: Mock<(key: string, value: string) => void>;
  /** Writes the value for real, for a test that lets one storage area work. */
  readonly write: (area: Storage, key: string, value: string) => void;
}

// A spy placed on a Storage object itself becomes a stored item in browsers, so watch the prototype
// and sort each call by the storage area it was made on. vi.restoreAllMocks() in test-setup.ts undoes it.
export function watchStorageWrites(): StorageWrites {
  const original = Storage.prototype.setItem;
  const local = vi.fn<(key: string, value: string) => void>();
  const session = vi.fn<(key: string, value: string) => void>();
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key: string, value: string) {
    if (this === localStorage) return local(key, value);
    if (this === sessionStorage) return session(key, value);
    return original.call(this, key, value);
  });
  return { local, session, write: (area, key, value) => original.call(area, key, value) };
}
