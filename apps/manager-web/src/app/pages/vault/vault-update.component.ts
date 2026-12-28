import { ExpiryDatePickerComponent } from '../../ui/expiry-date-picker.component';
import { PreserveDisclosureSizeDirective } from '../../ui/preserve-disclosure-size.directive';
import { expiryInstant, localDateAfterDays } from '../../ui/expiry-date';
import { SessionFailures } from '../session-failure';
import { NgTemplateOutlet } from '@angular/common';
import { HttpClient } from '@angular/common/http';
import { Component, computed, DestroyRef, effect, ElementRef, inject, signal, viewChild } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { ActivatedRoute, Router, RouterLink } from '@angular/router';
import { catchError, EMPTY, finalize, switchMap } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { confirmVaultChange } from '../confirm-vault-change';
import { InlineErrorComponent } from '../inline-error.component';
import { passwordViolationMessages } from '../password-violation-messages';
import { generateBrowserPassword } from '../tools/browser-password-generator';
import { generatorOptionsForPolicy } from '../tools/built-in-policy';
import { PasswordGeneratorOptionsComponent } from '../tools/password-generator-options.component';
import { defaultCharacterSelection, defaultPasswordLength } from '../tools/password-options';
import { VaultItem } from './vault-item';
import { ChangePasswordLinkComponent } from './change-password-link.component';
import { browserCanGenerate, SiteRulesLookup } from './site-rules';
import { SiteRulesNoteComponent } from './site-rules-note.component';
import { CredentialKind, generateBackupPassphrase, kindOf, PASSPHRASE_CHECK_LIMITED, kindText, kindViolations, linksToLogin } from './credential-kinds';
import { LoginLinkPickerComponent } from './login-link-picker.component';
import { itemRulesMessage } from './item-rules';
import { ItemRulesEditorComponent } from './item-rules-editor.component';

@Component({
  selector: 'kn-vault-update-page',
  imports: [ChangePasswordLinkComponent, ExpiryDatePickerComponent, FormsModule, NgTemplateOutlet, InlineErrorComponent, ItemRulesEditorComponent, LoginLinkPickerComponent, MatButtonModule, PasswordGeneratorOptionsComponent, PreserveDisclosureSizeDirective, RouterLink, SiteRulesNoteComponent],
  templateUrl: './vault-update.component.html',
  styleUrls: ['../page-shared.css', './vault-create.component.css', './vault-update.component.css'],
})
export class VaultUpdatePageComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly route = inject(ActivatedRoute);
  private readonly router = inject(Router);
  private readonly destroyRef = inject(DestroyRef);
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly session = this.auth.token();
  /** The rules and change-password link for the item's URL (ADR-0030 §3, §4), found by the server. */
  readonly siteRules = signal<SiteRulesLookup | null>(null);
  /** ADR-0032 §4: the item's own rules as the rotation form has them: the stored ones until the owner changes them. */
  readonly itemRules = signal<string | null>(null);
  /** The own rules the last answer was for. */
  private readonly answeredFor = signal<string | null | undefined>(undefined);
  readonly itemRulesRefused = signal<string | null>(null);
  /** The owner pressed Stop using these rules: only then does the save remove the stored ones. */
  readonly rulesStopped = signal(false);
  /** The server's answer for the rules the form has now, or null while it is on its way. */
  readonly currentRules = computed(() => this.answeredFor() === this.itemRules() ? this.siteRules() : null);
  private readonly policy = computed(() => this.currentRules()?.policy ?? null);
  private readonly generatorOptions = viewChild(PasswordGeneratorOptionsComponent);
  private readonly replacementInput = viewChild<ElementRef<HTMLInputElement>>('replacement');
  /** ADR-0039 §2: pasted rule text must not contain the new password or the username; the saved one isn't here. */
  readonly ruleSecrets = (): string[] => [this.replacementInput()?.nativeElement.value ?? '', this.username()];

  readonly rotating = this.route.snapshot.data['rotate'] === true;
  readonly item = signal<VaultItem | null>(null);
  /** ADR-0031: the item's kind, fixed since it was saved. */
  readonly kind = computed<CredentialKind>(() => kindOf(this.item()?.kind));
  readonly kindText = kindText;
  readonly linksToLogin = computed(() => linksToLogin(this.kind()));
  /** The page title: rotation is named by kind (ADR-0031 §6). */
  readonly title = computed(() => {
    if (!this.rotating) return 'Edit vault item';
    const kind = this.kind();
    if (kind === 'login') return 'Rotate password';
    if (kind === 'backup-passphrase') return 'Rotate passphrase';
    return kind === 'recovery-codes' ? 'Replace the list of recovery codes' : `Replace ${kindText[kind].secret.toLowerCase()}`;
  });
  /** The For link as edited; the item's own link until the owner changes it. */
  readonly forItem = signal<string | null>(null);
  readonly loading = signal(true);
  readonly pending = signal(false);
  readonly label = signal('');
  readonly username = signal('');
  readonly url = signal('');
  readonly expiryDate = signal<Date | null>(null);
  private readonly expiryPicker = viewChild(ExpiryDatePickerComponent);
  readonly noticeDays = signal<number | null>(null);
  readonly error = signal('');
  readonly details = signal<string[]>([]);
  readonly hasReplacement = signal(false);
  readonly replacementVisible = signal(false);
  readonly copyStatus = signal('');
  readonly generatorOpen = signal(false);
  readonly generationMode = signal<'policy' | 'custom'>('policy');
  readonly loadingPolicy = signal(false);
  /** The item's rules allow fewer characters than the browser generator makes. */
  readonly tooShortToGenerate = computed(() => {
    const rules = this.policy()?.rules;
    return rules ? !browserCanGenerate(rules) : false;
  });
  /** How the generator names the rules it follows. */
  readonly rulesName = computed(() => {
    const lookup = this.currentRules();
    if (lookup?.status === 'APPLIED' && lookup.site) return `the rules ${lookup.site.domain} publishes`;
    if (lookup?.status === 'ITEM_RULES') return 'the rules you confirmed for this item';
    const id = lookup?.policy.id;
    return id === 'keynest.default.v1' ? 'the Keynest default policy' : 'your account rules';
  });
  readonly policyRules = computed(() => {
    const rules = this.policy()?.rules;
    if (!rules || !browserCanGenerate(rules)) return null;
    const settings = generatorOptionsForPolicy(rules);
    return {
      ...settings,
      defaultLength: defaultPasswordLength(settings.minLength, settings.maxLength),
    };
  });

  constructor() {
    effect(() => {
      if (this.auth.token() !== this.session) {
        this.item.set(null);
        void this.router.navigateByUrl('/account');
      }
    });
    this.route.paramMap.pipe(
      switchMap((params) => {
        const input = this.replacementInput()?.nativeElement;
        if (input) input.value = '';
        this.hasReplacement.set(false);
        this.replacementVisible.set(false);
        this.copyStatus.set('');
        this.generatorOpen.set(false);
        this.generationMode.set('policy');
        this.loadingPolicy.set(false);
        this.siteRules.set(null);
        this.item.set(null);
        this.error.set('');
        this.details.set([]);
        const id = params.get('itemId');
        if (!id || !this.sessionActive()) {
          this.loading.set(false);
          return EMPTY;
        }
        this.loading.set(true);
        return this.http.get<VaultItem>(this.itemUrl(id), { headers: this.auth.authHeaders() }).pipe(
          catchError(() => {
            if (this.sessionActive()) this.error.set('Could not open this vault item.');
            return EMPTY;
          }),
          finalize(() => this.loading.set(false)),
        );
      }),
      takeUntilDestroyed(this.destroyRef),
    ).subscribe((item) => {
      if (!this.sessionActive()) return;
      this.label.set(item.label);
      this.username.set(item.username ?? '');
      this.url.set(item.url ?? '');
      this.expiryDate.set(null);
      this.noticeDays.set(item.notifyBeforeDays ?? null);
      this.forItem.set(item.forItem ?? null);
      this.itemRules.set(item.itemRules ?? null);
      this.itemRulesRefused.set(null);
      this.rulesStopped.set(false);
      this.item.set(item);
      // The rotation form shows the site's rules and its change-password link straight away.
      this.loadPolicy();
    });
  }

  setGeneratorOpen(open: boolean): void {
    this.generatorOpen.set(open);
    if (open) {
      this.loadPolicy();
    } else {
      this.generationMode.set('policy');
    }
  }

  /** The owner confirmed, replaced or stopped the item's own rules: the rules are asked for again. */
  itemRulesChanged(rules: string | null): void {
    this.itemRules.set(rules);
    this.itemRulesRefused.set(null);
    if (rules !== null) this.rulesStopped.set(false);
    this.loadPolicy();
  }

  stopItemRules(): void {
    this.rulesStopped.set(true);
  }

  loadPolicy(): void {
    const item = this.item();
    const itemRules = this.itemRules();
    // Site rules apply to logins only (ADR-0031 §1).
    if (!this.rotating || !item || kindOf(item.kind) !== 'login' || this.policy() || this.loadingPolicy() || !this.sessionActive()) return;
    this.loadingPolicy.set(true);
    this.http.post<SiteRulesLookup>(`${this.apiBaseUrl}/vault/site-rules`,
      itemRules ? { url: item.url ?? '', itemRules } : { url: item.url ?? '' }, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => {
        if (this.item() === item) this.loadingPolicy.set(false);
        // The owner changed the rules while this answer was on its way: ask again for the current ones.
        if (this.item() === item && this.itemRules() !== itemRules && !this.policy()) this.loadPolicy();
      }))
      .subscribe({
        next: (lookup) => {
          if (!this.sessionActive() || this.item() !== item) return;
          this.siteRules.set(lookup);
          this.answeredFor.set(itemRules);
        },
        error: (failure) => {
          if (this.item() !== item) return;
          this.siteRules.set(null);
          if (failure?.error?.code === 'VAULT_ITEM_RULES' && this.itemRules() === itemRules) {
            // Back to the item's stored rules: a refused new string never removes them.
            this.itemRulesRefused.set(itemRulesMessage(failure.error.violations?.[0]));
            this.itemRules.set(item.itemRules ?? null);
          }
        },
      });
  }

  generateReplacement(input: HTMLInputElement): void {
    const rules = this.policyRules();
    if (!this.rotating || !this.item() || !rules || this.pending() || !this.sessionActive()) return;

    const options = this.generatorOptions();
    const custom = this.generationMode() === 'custom';
    if (custom && !options) return;
    this.copyStatus.set('');
    this.error.set('');
    this.details.set([]);
    try {
      input.value = custom && options
        ? options.generate()
        : generateBrowserPassword(rules.defaultLength, defaultCharacterSelection, '', { ...rules, username: this.username() });
      this.replacementVisible.set(false);
      this.replacementChanged(input);
      this.copyStatus.set('Replacement generated.');
    } catch (failure) {
      this.error.set(failure instanceof Error ? failure.message : 'Could not generate a replacement password.');
    }
  }

  /** A replacement backup passphrase, made in this browser (ADR-0031 §1). */
  generatePassphrase(input: HTMLInputElement): void {
    if (!this.rotating || this.kind() !== 'backup-passphrase' || this.pending() || !this.sessionActive()) return;
    this.error.set('');
    this.details.set([]);
    try {
      input.value = generateBackupPassphrase(this.username());
      this.replacementVisible.set(false);
      this.replacementChanged(input);
      this.copyStatus.set('Replacement generated.');
    } catch (failure) {
      this.error.set(failure instanceof Error ? failure.message : 'Could not generate a replacement passphrase.');
    }
  }

  replacementChanged(input: HTMLInputElement | HTMLTextAreaElement): void {
    this.hasReplacement.set(Boolean(input.value));
    if (!input.value) this.replacementVisible.set(false);
    this.copyStatus.set('');
  }

  async copyReplacement(input: HTMLInputElement | HTMLTextAreaElement): Promise<void> {
    if (!this.sessionActive() || !input.value || this.pending()) return;
    const password = input.value;
    let message: string;
    try {
      await navigator.clipboard.writeText(password);
      message = 'Replacement copied.';
    } catch {
      message = 'Could not copy the replacement. Check your browser’s clipboard permissions.';
    }
    if (this.sessionActive() && input.isConnected && input.value === password) this.copyStatus.set(message);
  }

  save(event: Event, input?: HTMLInputElement | HTMLTextAreaElement): void {
    event.preventDefault();
    const item = this.item();
    if (!item || this.pending() || !this.sessionActive()) return;
    this.error.set('');
    this.details.set([]);

    if (this.expiryPicker()?.valid() === false) { this.error.set('Choose a valid expiry date.');return; }

    const kind = this.kind();
    const secretName = kindText[kind].secret.toLowerCase();
    let changes: { password?: string; policyId?: string; label?: string; username?: string; url?: string; forItem?: string; itemRules?: string };
    if (this.rotating && kind !== 'login') {
      const secret = input?.value;
      if (!secret?.trim()) {
        this.error.set(kind === 'backup-passphrase' ? 'Enter or generate a replacement passphrase.' : `Enter the new ${secretName}.`);
        return;
      }
      const violations = kindViolations(kind, secret, this.username());
      if (violations.length) {
        this.details.set(passwordViolationMessages(violations));
        this.error.set(`The new ${secretName} ${kind === 'recovery-codes' ? 'don’t' : 'doesn’t'} meet the rules for this kind of item.`);
        return;
      }
      if (!confirmVaultChange(kind === 'recovery-codes' ? 'replace-codes' : 'replace-secret')) return;
      changes = { password: secret };
    } else if (this.rotating) {
      const password = input?.value;
      if (!password?.trim()) {
        this.error.set('Enter or generate a replacement password.');
        return;
      }
      // ADR-0032 §5: new rules go with the new password while the server says they apply; an empty string removes
      // the stored ones, only after the owner chose to stop them.
      const rules = this.itemRules();
      const stored = item.itemRules ?? null;
      let itemRules: string | undefined;
      if (rules !== stored) {
        if (rules === null && !this.rulesStopped()) {
          this.error.set('Choose Use these rules for this item, Keep the saved rules or Stop using these rules before saving.');
          return;
        }
        if (rules !== null && !this.currentRules()) {
          // The check may have failed for another reason: ask again.
          if (!this.loadingPolicy()) this.loadPolicy();
          this.error.set('Wait until Keynest has checked these password rules, then save again.');
          return;
        }
        if (rules !== null && this.currentRules()?.status !== 'ITEM_RULES') {
          this.error.set('Keynest can’t use these rules for this item. Choose Stop using these rules, or change them.');
          return;
        }
        if (rules === null) itemRules = '';
        else if (this.currentRules()?.status === 'ITEM_RULES') itemRules = rules;
      }
      if (!confirmVaultChange('replace-password')) return;
      changes = { password, ...(this.policy() ? { policyId: this.policy()!.id } : {}), ...(itemRules !== undefined ? { itemRules } : {}) };
    } else {
      const label = this.label().trim();
      if (!label) {
        this.error.set('Enter a label for the vault item.');
        return;
      }
      const username = this.username().trim();
      const url = this.url().trim();
      changes = {};
      if (label !== item.label) changes.label = label;
      if (username !== (item.username ?? '')) changes.username = username;
      if (url !== (item.url ?? '')) changes.url = url;
      // An empty string clears the For link; leaving it out keeps it (ADR-0031 §3).
      if (linksToLogin(kind) && (this.forItem() ?? null) !== (item.forItem ?? null)) changes.forItem = this.forItem() ?? '';
    }

    const expiresAt = expiryInstant(this.expiryDate());
    const notifyBeforeDays = this.noticeDays();
    if (!Object.keys(changes).length && expiresAt === null && notifyBeforeDays === (item.notifyBeforeDays ?? null)) {
      void this.router.navigateByUrl('/vault');
      return;
    }
    if (input) {
      input.value = '';
      this.replacementChanged(input);
    }
    this.pending.set(true);
    this.http.put(this.itemUrl(item.id), { ...changes, expiresAt, notifyBeforeDays }, {
      headers: this.auth.authHeaders(),
    }).pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.pending.set(false)))
      .subscribe({
        next: () => {
          if (this.sessionActive() && this.item() === item) void this.router.navigateByUrl('/vault');
        },
        error: (failure) => {
          const { error } = failure;
          if (!this.sessionActive() || this.item() !== item) return;
          if (error?.code === 'VAULT_PASSWORD_POLICY') {
            this.details.set(passwordViolationMessages(error.violations));
            this.error.set(kind === 'login' ? 'The replacement password does not meet the vault policy.'
              : `The new ${secretName} ${kind === 'recovery-codes' ? 'don’t' : 'doesn’t'} meet the rules for this kind of item.`);
          } else if (error?.code === 'VAULT_ITEM_RULES') {
            this.error.set(itemRulesMessage(error.violations?.[0]));
          } else if (failure.status === 429 && error?.code === 'VAULT_PASSWORD_CHECK_LIMITED') {
            this.error.set(PASSPHRASE_CHECK_LIMITED);
          } else if (kind !== 'login' && failure.status === 409 && error?.code === 'VAULT_ITEM_DUPLICATE') {
            this.error.set(`${kind === 'recovery-codes' ? 'These' : 'This'} ${secretName} ${kind === 'recovery-codes' ? 'are' : 'is'} already saved on another item.`);
          } else {
            this.error.set(this.failures.message(failure, 'save this Vault item'));
          }
        },
      });
  }

  private itemUrl(id: string): string {
    return `${this.apiBaseUrl}/vault/items/${encodeURIComponent(id)}`;
  }

  private sessionActive(): boolean {
    return Boolean(this.session) && this.auth.token() === this.session;
  }
}
