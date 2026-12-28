import { ExpiryDatePickerComponent } from '../../ui/expiry-date-picker.component';
import { expiryInstant, localDateAfterDays } from '../../ui/expiry-date';
import { SessionFailures } from '../session-failure';
import { HttpClient } from '@angular/common/http';
import { Component, computed, DestroyRef, effect, ElementRef, inject, signal, untracked, viewChild } from '@angular/core';
import { takeUntilDestroyed, toObservable } from '@angular/core/rxjs-interop';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { Router, RouterLink } from '@angular/router';
import { catchError, debounceTime, distinctUntilChanged, finalize, map, of, Subject, switchMap } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { InlineErrorComponent } from '../inline-error.component';
import { passwordViolationMessages } from '../password-violation-messages';
import { generatorOptionsForPolicy } from '../tools/built-in-policy';
import { PasswordGeneratorOptionsComponent } from '../tools/password-generator-options.component';
import { browserCanGenerate, SiteRulesLookup } from './site-rules';
import { SiteRulesNoteComponent } from './site-rules-note.component';
import { CredentialKind, credentialKinds, PASSPHRASE_CHECK_LIMITED, kindOf, kindText, kindViolations, linksToLogin, SEPARATION_NOTE, serverGenerates } from './credential-kinds';
import { LoginLinkPickerComponent } from './login-link-picker.component';
import { CompanionReceiver } from './companion-receiver';
import { itemRulesMessage } from './item-rules';
import { ItemRulesEditorComponent } from './item-rules-editor.component';

@Component({
  selector: 'kn-vault-create-page',
  imports: [ExpiryDatePickerComponent, FormsModule, InlineErrorComponent, ItemRulesEditorComponent, LoginLinkPickerComponent, MatButtonModule, PasswordGeneratorOptionsComponent, RouterLink, SiteRulesNoteComponent],
  providers: [CompanionReceiver],
  templateUrl: './vault-create.component.html',
  styleUrls: ['../page-shared.css', './vault-create.component.css'],
})
export class VaultCreatePageComponent {
  private readonly http = inject(HttpClient);
  private readonly router = inject(Router);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly destroyRef = inject(DestroyRef);
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly session = this.auth.token();
  private readonly options = viewChild(PasswordGeneratorOptionsComponent);
  private readonly passwordField = viewChild<ElementRef<HTMLInputElement>>('password');
  /** ADR-0039 §2: pasted rule text must not contain the password or username typed here. */
  readonly ruleSecrets = (): string[] => [this.passwordField()?.nativeElement.value ?? '', this.username()];
  /** ADR-0031 §1: the kind is picked first and fixed once the item is saved. */
  readonly kind = signal<CredentialKind>('login');
  readonly kinds = credentialKinds;
  readonly kindText = kindText;
  readonly separationNote = SEPARATION_NOTE;
  readonly linksToLogin = computed(() => linksToLogin(this.kind()));
  readonly canGenerate = computed(() => this.kind() === 'login' || serverGenerates(this.kind()));
  /** The For link of an authenticator key or recovery codes (ADR-0031 §3). */
  readonly forItem = signal<string | null>(null);
  readonly label = signal('');
  readonly username = signal('');
  readonly url = signal('');
  /** ADR-0032 §3: what the browser companion read from a page, passed on while this form is open. */
  readonly companion = inject(CompanionReceiver);
  /** ADR-0032 §4: the item's own rules, once the owner confirms them; null until then. */
  readonly itemRules = signal<string | null>(null);
  /** Why the server refused the confirmed rules, in plain words. */
  readonly itemRulesRefused = signal<string | null>(null);

  /**
   * The last rules answer and the URL and own rules it is for (ADR-0030 §3, ADR-0032 §4); the server finds the rules
   * from the URL and decides whether the item's own rules apply.
   */
  private readonly lookup = signal<{ url: string; itemRules: string | null; result: SiteRulesLookup } | null>(null);
  private readonly lookups = new Subject<{ url: string; itemRules: string | null }>();
  /** The rules for the URL and own rules as they are now, or null while they load or after a failure. */
  readonly siteRules = computed(() => {
    const lookup = this.lookup();
    return lookup && lookup.url === this.url().trim() && lookup.itemRules === this.itemRules() ? lookup.result : null;
  });
  /** Only a login follows the account's or the website's rules; other kinds use their own (ADR-0031 §1). */
  private readonly policy = computed(() => this.kind() === 'login' ? this.siteRules()?.policy ?? null : null);
  readonly loadingPolicy = signal(false);
  readonly lookupFailed = signal(false);
  readonly policyRules = computed(() => {
    const rules = this.policy()?.rules;
    return rules && browserCanGenerate(rules) ? generatorOptionsForPolicy(rules) : null;
  });
  /** The item's rules allow fewer characters than the browser generator makes. */
  readonly tooShortToGenerate = computed(() => {
    const rules = this.policy()?.rules;
    return rules ? !browserCanGenerate(rules) : false;
  });
  readonly expiryDate = signal<Date | null>(localDateAfterDays(90));
  private readonly expiryPicker = viewChild(ExpiryDatePickerComponent);
  readonly noticeDays = signal<number | null>(14);
  readonly mode = signal<'existing' | 'generate'>('existing');
  readonly saving = signal(false);
  readonly error = signal('');
  readonly details = signal<string[]>([]);

  constructor() {
    effect(() => {
      if (this.auth.token() !== this.session) {
        void this.router.navigateByUrl('/account');
      }
    });
    this.companion.listen(this.destroyRef);
    // A page reading names its page: it fills an empty address, and the owner can still change it.
    effect(() => {
      const page = this.companion.reading();
      if (page && !untracked(() => this.url().trim())) this.url.set(page.origin);
    });
    this.lookups.pipe(
      switchMap(({ url, itemRules }) => {
        this.loadingPolicy.set(true);
        this.lookupFailed.set(false);
        // A refusal stays shown until the owner confirms other rules.
        if (itemRules) this.itemRulesRefused.set(null);
        return this.http.post<SiteRulesLookup>(`${this.apiBaseUrl}/vault/site-rules`,
          itemRules ? { url, itemRules } : { url }, { headers: this.auth.authHeaders() })
          .pipe(map((result) => ({ url, itemRules, result })), catchError((failure) => {
            if (failure?.error?.code === 'VAULT_ITEM_RULES') {
              // A late refusal of rules that are no longer the ones chosen says nothing about the form.
              if (this.itemRules() !== itemRules) return of(null);
              // The server could not read the rules: they are no longer confirmed, and the owner sees why.
              this.itemRulesRefused.set(itemRulesMessage(failure.error.violations?.[0]));
              this.itemRules.set(null);
            } else {
              this.lookupFailed.set(true);
            }
            return of(null);
          }), finalize(() => this.loadingPolicy.set(false)));
      }),
      takeUntilDestroyed(this.destroyRef),
    ).subscribe((answer) => {
      if (answer && this.auth.token() === this.session) this.lookup.set(answer);
    });
    // Site rules apply to logins only, so other kinds ask for none.
    toObservable(computed(() => this.kind() === 'login' ? { url: this.url().trim(), itemRules: this.itemRules() } : null))
      .pipe(debounceTime(300), distinctUntilChanged((a, b) => a?.url === b?.url && a?.itemRules === b?.itemRules),
        takeUntilDestroyed(this.destroyRef))
      .subscribe((key) => { if (key !== null) this.lookups.next(key); });
  }

  selectMode(mode: 'existing' | 'generate', passwordInput: HTMLInputElement): void {
    this.mode.set(mode);
    passwordInput.value = '';
    this.error.set('');
    this.details.set([]);
  }

  /** New rules clear the last refusal at once; an edit that unconfirms them leaves the reason on the page. */
  itemRulesChanged(rules: string | null): void {
    this.itemRules.set(rules);
    if (rules) this.itemRulesRefused.set(null);
  }

  /** Changes the kind before saving: the secret, the link and the source are cleared, and expiry suits the kind. */
  selectKind(value: string, ...inputs: (HTMLInputElement | HTMLTextAreaElement)[]): void {
    const kind = kindOf(value);
    if (kind === this.kind()) return;
    this.kind.set(kind);
    for (const input of inputs) input.value = '';
    this.mode.set('existing');
    this.forItem.set(null);
    // Only a website password has its own rules (ADR-0032 §4).
    this.itemRules.set(null);
    this.itemRulesRefused.set(null);
    this.error.set('');
    this.details.set([]);
    // Authenticator keys and recovery codes rarely expire; the owner can still set a date.
    this.expiryDate.set(linksToLogin(kind) ? null : localDateAfterDays(90));
  }

  /** Asks again for the rules of the URL as it is now, after a failure. */
  loadPolicy(): void {
    if (this.policy() || this.loadingPolicy()) return;
    this.lookups.next({ url: this.url().trim(), itemRules: this.itemRules() });
  }

  save(event: Event, passwordInput: HTMLInputElement | HTMLTextAreaElement): void {
    event.preventDefault();
    if (this.saving() || !this.session || this.auth.token() !== this.session) return;
    this.error.set('');
    this.details.set([]);
    const label = this.label().trim();
    if (!label) {
      this.error.set('Enter a label for the vault item.');
      return;
    }

    if (this.expiryPicker()?.valid() === false) { this.error.set('Choose a valid expiry date.');return; }

    const kind = this.kind();
    const secretName = kindText[kind].secret.toLowerCase();
    // ADR-0032 §4: confirmed rules go only with the server's answer for them, so they are never dropped unseen.
    if (kind === 'login' && this.itemRules() && !this.siteRules()) {
      if (!this.loadingPolicy()) this.loadPolicy();
      this.error.set('Wait until Keynest has checked these password rules, then save again.');
      return;
    }

    const plural = kind === 'recovery-codes';
    let password = passwordInput.value;
    const serverGenerated = kind !== 'login' && this.mode() === 'generate' && serverGenerates(kind);
    if (serverGenerated) {
      password = '';
    } else if (kind !== 'login') {
      if (!password.trim()) {
        this.error.set(serverGenerates(kind) ? `Enter a ${secretName} or choose Generate on save.` : `Enter the ${secretName}.`);
        return;
      }
      const violations = kindViolations(kind, password, this.username().trim());
      if (violations.length) {
        this.details.set(passwordViolationMessages(violations));
        this.error.set(`The ${secretName} ${plural ? 'don’t' : 'doesn’t'} meet the rules for this kind of item.`);
        return;
      }
    } else if (this.mode() === 'generate') {
      const options = this.options();
      if (!options) {
        this.error.set('Load the Vault policy before generating a password.');
        return;
      }
      try {
        password = options.generate();
      } catch (failure) {
        this.error.set(failure instanceof Error ? failure.message : 'Could not generate a password.');
        return;
      }
    }
    if (!serverGenerated && !password.trim()) {
      this.error.set('Enter an existing password or choose Generate on save.');
      return;
    }
    passwordInput.value = '';
    this.saving.set(true);
    this.http.post(`${this.apiBaseUrl}/vault/items`, {
      label,
      username: this.username(),
      url: this.url(),
      expiresAt: expiryInstant(this.expiryDate()),
      notifyBeforeDays: this.noticeDays(),
      kind,
      ...(linksToLogin(kind) && this.forItem() ? { forItem: this.forItem() } : {}),
      generate: serverGenerated,
      policyId: this.policy()?.id,
      // Sent only while the server says they apply, so a stale form cannot send rules it did not show.
      ...(kind === 'login' && this.itemRules() && this.siteRules()?.status === 'ITEM_RULES' ? { itemRules: this.itemRules() } : {}),
      ...(serverGenerated ? {} : { password }),
    }, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.saving.set(false)))
      .subscribe({
        next: () => {
          if (this.auth.token() === this.session) void this.router.navigateByUrl('/vault');
        },
        error: (failure) => {
          const { error, status } = failure;
          if (this.auth.token() !== this.session) return;
          if (status === 409 && error?.code === 'VAULT_ITEM_DUPLICATE') {
            this.error.set(kind === 'login' ? 'This login is already saved in your Vault.' : `${plural ? 'These' : 'This'} ${secretName} ${plural ? 'are' : 'is'} already saved in your Vault.`);
          } else if (error?.code === 'VAULT_PASSWORD_POLICY') {
            this.details.set(passwordViolationMessages(error.violations));
            this.error.set(kind === 'login' ? 'The password does not meet the vault policy.' : `The ${secretName} ${plural ? 'don’t' : 'doesn’t'} meet the rules for this kind of item.`);
          } else if (error?.code === 'VAULT_ITEM_RULES') {
            this.error.set(itemRulesMessage(error.violations?.[0]));
          } else if (status === 429 && error?.code === 'VAULT_PASSWORD_CHECK_LIMITED') {
            this.error.set(PASSPHRASE_CHECK_LIMITED);
          } else {
            this.error.set(this.failures.message(failure, 'create this Vault item'));
          }
        },
      });
  }
}
