import { Injectable } from '@angular/core';

/** Local storage key of the browser check (ADR-0025 §3). Versioned so a later format can start afresh. */
export const REVEALED_GENERATIONS_KEY = 'keynest.revealedGenerations.v1';
const ITEM_ID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * What a reveal's generation says compared with the highest one this browser has seen for the item. A reveal with no
 * generation for an item this browser holds a record for counts as older: rows never move below item AAD v2 on their
 * own, so a missing generation there means the row was put back from before.
 */
export type GenerationCheck = 'recorded' | 'older' | 'unchecked';

/**
 * ADR-0025 §3 browser check. Keeps, in this browser's local storage, the highest generation each Vault item was
 * revealed at, and reports a reveal that comes back lower: a sign that the server's data was rolled back. Only item IDs
 * and generations are stored, never labels, accounts or secrets. Item IDs are random and belong to one account, so the
 * record is per account without naming it. Only generations from a reveal are used, because only a reveal's decryption
 * proves them (item AAD v2); a reveal from a row without one is not checked unless this browser saw the item at a
 * generation before. The check warns and never repairs; only the owner's explicit {@link accept} lowers a record.
 * Tabs share the record with a read and a write, so two reveals at the same instant may keep the lower of two values.
 */
@Injectable({ providedIn: 'root' })
export class RevealedGenerations {
  /** Compares a reveal's generation with this browser's record and keeps the higher one. */
  check(itemId: string, generation: unknown): GenerationCheck {
    if (!ITEM_ID.test(itemId)) return 'unchecked';
    const id = itemId.toLowerCase();
    const record = this.read();
    const highest = record[id];
    if (!isGeneration(generation)) return highest !== undefined && (generation === null || generation === undefined) ? 'older' : 'unchecked';
    if (highest !== undefined && generation < highest) return 'older';
    if (highest !== generation) { record[id] = generation;this.write(record); }
    return 'recorded';
  }

  /**
   * The owner checked an older version and keeps it, for example after a deliberate database-backup restore: the record
   * takes the revealed generation, or drops the item when the reveal had none, so later reveals of it stop warning.
   */
  accept(itemId: string, generation: number | null): void {
    if (!ITEM_ID.test(itemId)) return;
    const record = this.read();
    if (isGeneration(generation)) record[itemId.toLowerCase()] = generation;else delete record[itemId.toLowerCase()];
    this.write(record);
  }

  /** Drops items the owner deleted from this browser, so an item restored later at generation 1 is not flagged. */
  forget(itemIds: Iterable<string>): void {
    const record = this.read();
    let changed = false;
    for (const id of itemIds) {
      const key = id.toLowerCase();
      if (key in record) { delete record[key];changed = true; }
    }
    if (changed) this.write(record);
  }

  private read(): Record<string, number> {
    const record: Record<string, number> = Object.create(null) as Record<string, number>;
    let parsed: unknown;
    try { parsed = JSON.parse(localStorage.getItem(REVEALED_GENERATIONS_KEY) ?? '{}'); } catch { return record; }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) return record;
    for (const [id, generation] of Object.entries(parsed)) {
      if (ITEM_ID.test(id) && isGeneration(generation)) record[id.toLowerCase()] = Math.max(record[id.toLowerCase()] ?? 0, generation);
    }
    return record;
  }

  private write(record: Record<string, number>): void {
    try {
      if (Object.keys(record).length) localStorage.setItem(REVEALED_GENERATIONS_KEY, JSON.stringify(record));
      else localStorage.removeItem(REVEALED_GENERATIONS_KEY);
    } catch {
      // Storage full or blocked: the check is a second signal and the reveal still works without it.
    }
  }
}

function isGeneration(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value >= 1;
}
