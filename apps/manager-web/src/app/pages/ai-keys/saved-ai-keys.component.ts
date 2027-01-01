import { Component, DestroyRef, ElementRef, Injector, afterNextRender, computed, inject, signal, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { RouterLink } from '@angular/router';
import { Subscription, finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { BrowserSessionService } from '../../auth/browser-session.service';
import { ProviderKeyInputDirective } from '../../ui/provider-key-input.directive';
import { InlineErrorComponent } from '../inline-error.component';
import { SavedAiKey, SavedAiKeys, aiFailureCode, keyDate } from './saved-ai-keys';

/** Who runs the provider, for "revoke it at …". */
const COMPANIES: Readonly<Record<string, string>> = { gemini: 'Google', anthropic: 'Anthropic' };

function company(key: { providerId: string; providerName: string }): string {
  return Object.hasOwn(COMPANIES, key.providerId) ? COMPANIES[key.providerId] : key.providerName;
}

/**
 * A key for a server the operator changed or took away: the server knows only its ID, so it sends that as the name
 * (ADR-0042 §4). The key can't be used for the changed address, only removed.
 */
function gone(key: { providerId: string; providerName: string }): boolean {
  return key.providerId.startsWith('custom-') && key.providerName === key.providerId;
}

/** Account → AI settings → Saved keys (ADR-0041 §9): the owner's saved provider keys, saving, replacing and removing. */
@Component({
  selector: 'kn-saved-ai-keys',
  imports: [InlineErrorComponent, MatButtonModule, ProviderKeyInputDirective, RouterLink],
  templateUrl: './saved-ai-keys.component.html',
  styleUrls: ['../page-shared.css', './saved-ai-keys.component.css'],
})
export class SavedAiKeysComponent {
  readonly saved = inject(SavedAiKeys);
  private readonly auth = inject(AuthService);
  private readonly sessions = inject(BrowserSessionService);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  /** A session kept in the browser's cookie can save and use keys; a bearer session can only list and remove them. */
  readonly browserSession = this.auth.browserCookie;
  private request?: Subscription;
  private readonly keyInput = viewChild<ElementRef<HTMLInputElement>>('newKey');
  private readonly providerChoice = viewChild<ElementRef<HTMLSelectElement>>('providerChoice');
  private readonly top = viewChild<ElementRef<HTMLElement>>('top');
  private readonly confirmRemove = viewChild('confirmRemove', { read: ElementRef });
  readonly busy = signal(false);
  readonly error = signal('');
  readonly notice = signal('');
  /** The provider of the key being saved; the form shows while it isn't null. Empty until the owner chooses one. */
  readonly saving = signal<string | null>(null);
  /** The provider of the key the owner is asked about before it is removed. */
  readonly removing = signal<string | null>(null);
  readonly date = keyDate;
  readonly company = company;
  readonly gone = gone;
  /** Providers without a saved key: **Save a key** offers these, **Replace** the others. */
  readonly unsaved = computed(() => this.saved.providers()
    .filter((provider) => provider.needsKey && !this.saved.keys().some((key) => key.providerId === provider.id)));
  readonly replacing = computed(() => this.saved.keys().some((key) => key.providerId === this.saving()));
  readonly savingName = computed(() => this.name(this.saving()));
  /** Keynest can't ask about a key at a server the operator added, or where the provider documents no way to (ADR-0042 §7). */
  readonly unchecked = computed(() => this.saved.providers().find(({ id }) => id === this.saving())?.checksKey === false);
  readonly canSave = computed(() => this.saved.available() && this.saved.secondFactor());

  constructor() {
    this.saved.load();
  }

  canReplace(key: SavedAiKey): boolean {
    return this.canSave() && this.saved.providers().some((provider) => provider.id === key.providerId);
  }

  usage(): string {
    const { count, since } = this.saved.uses();
    // Older events may be gone, so the count says since when when that is less than the seven days it asks for.
    const days = since ? (Date.now() - Date.parse(since)) / 86_400_000 : 7;
    return `Saved keys were used ${count === 1 ? 'about once' : count ? `about ${count} times` : 'no times'} `
      + (days < 6.9 ? `since ${keyDate(since)}.` : 'in the last seven days.');
  }

  begin(providerId: string): void {
    if (this.busy()) return;
    this.reset();
    this.saving.set(providerId);
    this.focus(providerId ? this.keyInput : this.providerChoice);
  }

  /** Opens the form for a new key. With more than one provider the owner chooses, so no key goes to a wrong one. */
  add(): void {
    const unsaved = this.unsaved();
    this.begin(unsaved.length === 1 ? unsaved[0].id : '');
  }

  chooseProvider(id: string): void {
    this.clearKey();
    this.saving.set(id);
  }

  askRemove(providerId: string): void {
    if (this.busy()) return;
    this.reset();
    this.removing.set(providerId);
    this.focus(this.confirmRemove);
  }

  cancel(): void {
    this.request?.unsubscribe();
    this.reset();
    this.focus(this.top);
  }

  /** The key stays in its field until Keynest knows it's the owner, and returns there if it has to ask a second time, so
   * closing that question loses nothing. */
  save(event: Event): void {
    event.preventDefault();
    const providerId = this.saving();
    if (this.busy() || !providerId) return;
    const name = this.savingName();
    const unchecked = this.unchecked();
    this.error.set('');
    this.notice.set('');
    if (this.saved.asking()) {
      this.error.set('Keynest is still checking another saved key. Try again in a moment.');
      return;
    }
    if (!/^[\x21-\x7e]{1,4096}$/.test(this.keyInput()?.nativeElement.value ?? '')) {
      this.error.set(`Enter the ${name} API key without spaces.`);
      return;
    }
    const session = this.auth.token();
    let key = '';
    let answered = false;
    this.request = this.saved.save(providerId, () => {
      this.busy.set(true);
      key ||= this.keyInput()?.nativeElement.value ?? '';
      this.clearKey();
      return key;
    }).pipe(finalize(() => { key = '';this.busy.set(false); })).subscribe({
      next: ({ checked }) => {
        answered = true;
        if (this.auth.token() !== session) return;
        this.reset();
        this.notice.set(checked ? `${name} accepted this key, and Keynest saved it.`
          : `Keynest saved this key ${unchecked ? `for ${name} without checking it` : `but couldn’t check it with ${name}`}. You’ll know when you first use it.`);
        this.focus(this.top);
      },
      error: (failure) => {
        if (this.auth.token() !== session) return;
        this.error.set(this.message(failure, name, 'save'));
        this.focus(this.keyInput);
      },
      complete: () => {
        const field = this.keyInput()?.nativeElement;
        if (!answered && key && field && this.auth.token() === session) field.value = key;
      },
    });
  }

  remove(): void {
    const key = this.saved.keys().find(({ providerId }) => providerId === this.removing());
    if (this.busy() || !key) return;
    const session = this.auth.token();
    this.error.set('');
    this.busy.set(true);
    this.request = this.saved.remove(key.providerId).pipe(finalize(() => this.busy.set(false))).subscribe({
      next: () => {
        if (this.auth.token() !== session) return;
        this.reset();
        this.notice.set(`${gone(key) ? 'The saved key for a server that is no longer offered' : `Your saved ${key.providerName} key`} is removed. Older backups of this server can still hold it, encrypted. To make this key useless everywhere, also revoke it ${gone(key) ? 'on that server' : `at ${company(key)}`}.`);
        this.focus(this.top);
      },
      error: (failure) => {
        if (this.auth.token() !== session) return;
        this.error.set(this.message(failure, gone(key) ? 'this server' : key.providerName, 'remove'));
        this.focus(this.confirmRemove);
      },
    });
  }

  private name(id: string | null): string {
    return this.saved.providers().find((provider) => provider.id === id)?.name ?? 'AI provider';
  }

  private reset(): void {
    this.clearKey();
    this.error.set('');
    this.notice.set('');
    this.saving.set(null);
    this.removing.set(null);
  }

  private clearKey(): void {
    const field = this.keyInput()?.nativeElement;
    if (field) field.value = '';
  }

  private focus(target: () => ElementRef<HTMLElement> | undefined): void {
    // The section can close while a request is still running.
    if (this.destroyRef.destroyed) return;
    afterNextRender(() => target()?.nativeElement.focus(), { injector: this.injector });
  }

  private message(failure: unknown, name: string, action: 'save' | 'remove'): string {
    const status = (failure as { status?: unknown } | null)?.status;
    const code = aiFailureCode(failure);
    switch (code) {
      case 'AI_KEY_NOT_ACCEPTED': case 'AI_CREDENTIAL_INVALID': case 'AI_CREDENTIAL_REQUIRED':
        return `${name} did not accept this key, so Keynest didn’t save it.`;
      case 'AI_KEY_SECOND_FACTOR_OFF': return 'Turn on two-step sign-in first. Keynest saves keys only while it is on.';
      case 'AI_KEY_PROOF_REQUIRED': return 'Keynest needs to confirm it’s you again. Paste the key and try again.';
      case 'AI_KEY_DEMO_KEY': case 'AI_KEY_CUSTODY_NOT_READY':
        return 'This Keynest server isn’t set up to protect saved keys yet. A Keynest administrator can change that.';
      case 'AI_SAVED_KEYS_DISABLED': case 'AI_DISABLED': case 'AI_KEY_SESSION_REQUIRED':
        this.saved.load();
        return 'Saving keys is turned off on this Keynest server.';
      case 'AI_PROVIDER_UNSUPPORTED': return `${name} isn’t set up on this Keynest server any more. Reload the page.`;
      case 'AI_RATE_LIMITED': case 'AI_CAPACITY_LIMITED': return 'Too many AI requests right now. Wait a minute and try again.';
    }
    if (status === 401) return 'Your session expired. Sign in again.';
    if (status === 403 && code?.startsWith('browser_csrf')) {
      void this.sessions.refreshPresentation();
      return 'This request was refused because the page was out of date. Try again.';
    }
    if (status === 429) return 'Too many attempts. Wait a minute and try again.';
    if (typeof status === 'number' && status > 0) return `Keynest couldn’t ${action} this key. Try again later.`;
    // No answer: the server may have done it, so the list says.
    this.saved.load();
    return action === 'save' ? 'Keynest did not answer. Check the list to see whether the key was saved, then try again.'
      : 'Keynest did not answer. Check the list to see whether the key is gone, then try again.';
  }
}
