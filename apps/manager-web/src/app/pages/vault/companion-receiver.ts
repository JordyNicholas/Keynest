import { DestroyRef, Injectable, signal } from '@angular/core';
import { COMPANION_READY, COMPANION_VERSION, CompanionReading, companionReadingFrom } from './item-rules';

/**
 * Receives the browser companion's reading on the add form (ADR-0032 §3). While the form is open it listens for one
 * message from the extension's script on this page and announces that it is ready, so a reading kept by the extension
 * is passed on. The reading stays in memory; leaving the form drops it.
 */
@Injectable()
export class CompanionReceiver {
  readonly reading = signal<CompanionReading | null>(null);

  /** Starts listening until `destroyRef` ends; `win` is the page's window. */
  listen(destroyRef: DestroyRef, win: Window = window, clock: () => number = Date.now): void {
    const onMessage = (event: MessageEvent) => {
      const reading = companionReadingFrom(event, win, clock());
      if (reading) this.reading.set(reading);
    };
    win.addEventListener('message', onMessage);
    destroyRef.onDestroy(() => {
      win.removeEventListener('message', onMessage);
      this.reading.set(null);
    });
    // Only this page's own scripts, the extension's among them, receive the announcement.
    win.postMessage({ type: COMPANION_READY, version: COMPANION_VERSION }, win.location.origin);
  }

  clear(): void {
    this.reading.set(null);
  }
}
