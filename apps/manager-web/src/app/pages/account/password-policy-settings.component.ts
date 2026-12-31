import { Component, DestroyRef, effect, inject, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { FormsModule } from '@angular/forms';
import { MatButtonModule } from '@angular/material/button';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Subscription, finalize } from 'rxjs';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';
import { BuiltInPolicy } from '../tools/built-in-policy';
import { CharacterClassName, CharacterSets, SetMember } from '../tools/character-rules';
import { describeSet } from '../tools/password-policy-checks';
import { SessionFailures } from '../session-failure';
import { InlineErrorComponent } from '../inline-error.component';
import { fieldLabel, ruleChanges } from './rule-changes';
import { PolicyImpact, impactSummary } from './impact-summary';
import { MatDialog, MatDialogRef } from '@angular/material/dialog';
import { UnlockRevealsDialogComponent } from '../vault/unlock-reveals-dialog.component';

export { describeSets, fieldLabel, ruleChanges } from './rule-changes';

type Rules = BuiltInPolicy['rules'];
/** GET and PUT /account/password-policy: the account rules, and whether listed sites' own rules apply (ADR-0030 §3). */
type AccountPolicy = BuiltInPolicy & { siteRules?: boolean; aiRulesSuggest?: boolean };

/** POST /account/password-policy/convert (ADR-0030 §7): the same rules in all three forms; nothing is stored. */
export type ConvertedPolicy = {
  rules: Rules;
  siteRules: string | null;
  notCarried: string[];
  policyFile: string | null;
  notes: string[];
  fromAccount: string[];
  notKept: string[];
  accountProblems: string[];
};

/** Largest policy file the settings read, as the API allows. */
export const maxPolicyFileBytes = 16_384;

const classOptions: readonly { key: CharacterClassName; label: string }[] = [
  { key: 'lower', label: 'Lowercase letters' }, { key: 'upper', label: 'Uppercase letters' },
  { key: 'digit', label: 'Numbers' }, { key: 'special', label: 'Symbols and space' },
];

@Component({
  selector: 'kn-password-policy-settings',
  imports: [FormsModule, MatButtonModule, InlineErrorComponent],
  styleUrl: '../page-shared.css',
  template: `
    <kn-inline-error [(message)]="error" />
    @if (rules; as rules) {
      <form ngNativeValidate (ngSubmit)="save()" (input)="impact.set('')" (change)="impact.set('')">
        <p>These rules apply to generation, checking, new Vault passwords and rotation.</p>
        <label>Password policy
          <select name="mode" [(ngModel)]="mode">
            <option value="default">Keynest default</option>
            <option value="length-blocklist">Length and blocklist</option>
            <option value="custom">Custom account rules</option>
          </select>
        </label>
        @if (mode === 'length-blocklist') {
          <p>At least 15 characters, up to 128. Spaces are allowed and no character types are required. Passwords do
            not expire. Five or more identical characters in a row and the saved username are refused, as are your
            blocked strings and any common passwords your server's operator has listed.</p>
          <label>Blocked strings, separated by commas
            <input type="text" name="presetBlocked" maxlength="1300" [(ngModel)]="blocked" />
          </label>
          <p>Matching ignores letter case. Up to 20 strings of up to 64 characters.</p>
        }
        @if (mode === 'custom') {
          <label>Minimum length
            <input type="number" name="minLength" min="8" [max]="rules.maxLength" required [(ngModel)]="rules.minLength" />
          </label>
          <label>Maximum length
            <input type="number" name="maxLength" [min]="rules.minLength" max="128" required [(ngModel)]="rules.maxLength" />
          </label>
          <fieldset><legend>Required characters</legend>
            @for (option of options; track option.key) {
              <label class="checkbox"><input type="checkbox" [name]="option.key" [(ngModel)]="rules[option.key]" />{{ option.label }}</label>
            }
          </fieldset>
          <label>Minimum different character types
            <input type="number" name="categories" min="0" max="4" required [(ngModel)]="rules.minCategories" />
          </label>
          <p>Types are lowercase letters, uppercase letters, numbers and symbols. Required types also count.</p>
          <label class="checkbox"><input type="checkbox" name="ambiguous" [(ngModel)]="rules.excludeAmbiguous" />Exclude 0, O, I, l and 1 because they can look alike</label>
          <label class="checkbox"><input type="checkbox" name="whitespace" [(ngModel)]="rules.forbidWhitespace" />Exclude spaces and other whitespace</label>
          <label class="checkbox"><input type="checkbox" name="username" [(ngModel)]="rules.forbidUsernameSubstring" />Exclude the saved username or email name (three or more characters)</label>
          <label>Blocked strings, separated by commas
            <input type="text" name="blocked" maxlength="1300" [(ngModel)]="blocked" />
          </label>
          <p>Matching ignores letter case. Leave empty to allow all strings.</p>
          <label class="checkbox"><input type="checkbox" name="repetitions" [(ngModel)]="repetitions" />Reject four or more identical characters in a row</label>
          <label>Longest run of one character (optional)
            <input type="number" name="maxConsecutive" min="1" max="16" [(ngModel)]="rules.maxConsecutive" />
          </label>
          <fieldset><legend>Allowed characters</legend>
            <label class="checkbox"><input type="checkbox" name="limitCharacters" [(ngModel)]="limitCharacters" />Allow only the characters chosen here</label>
            @if (limitCharacters) {
              @for (option of classes; track option.key) {
                <label class="checkbox"><input type="checkbox" [name]="'allow-' + option.key" [(ngModel)]="allowedClasses[option.key]" />{{ option.label }}</label>
              }
              <label>Other characters
                <input type="text" name="customCharacters" maxlength="95" spellcheck="false" [(ngModel)]="customCharacters" />
              </label>
              @if (requiredGroups.length) {
                <p>Each password also needs one character from each of these groups: {{ requiredGroupsText() }}.</p>
                <button mat-stroked-button type="button" (click)="requiredGroups = []">Remove required groups</button>
              }
            } @else {
              <p>Any character may be used.</p>
            }
          </fieldset>
        }
        <div class="row">
          <button mat-flat-button type="submit" [disabled]="saving() || checking()">Save password policy</button>
          <button mat-stroked-button type="button" [disabled]="saving() || checking()" (click)="checkImpact()">Check impact</button>
        </div>
        <p role="status">{{ status() }}</p>
        <p role="status" class="impact">{{ impact() }}</p>
      </form>

      <section aria-labelledby="site-rules-heading">
        <h3 id="site-rules-heading">Websites’ own rules</h3>
        <p>Some websites publish the password rules they accept, in a list shared by password managers. When a Vault
          item’s address is on that list, Keynest generates and checks its password with the site’s rules instead of
          yours, so the password works there. A site’s rules can be weaker than yours when the site does not accept
          more.</p>
        <label class="checkbox"><input type="checkbox" name="siteRulesOn" [ngModel]="siteRulesOn()"
          [ngModelOptions]="{ standalone: true }" [disabled]="switching() || saving()" (ngModelChange)="switchSiteRules($event)" />Use
          websites’ own rules for their Vault items</label>
        <p role="status">{{ switchStatus() }}</p>
      </section>

      <section aria-labelledby="policy-files-heading">
        <h3 id="policy-files-heading">Policy files and site rules</h3>
        <p>These use your saved rules. A policy file holds the rules as JSON; site rules are the short form some
          password managers and websites use.</p>
        <div class="row">
          <button mat-stroked-button type="button" [disabled]="converting()" (click)="download()">Download policy file</button>
          <button mat-stroked-button type="button" [disabled]="converting()" (click)="copySiteRules()">Copy as site rules</button>
          <label class="file-button">Load policy file
            <input type="file" accept="application/json,.json" (change)="loadFile($event)" />
          </label>
        </div>
        @if (siteRules(); as text) {
          <p>Site rules: <code>{{ text }}</code></p>
        }
        @if (notCarried().length) {
          <p>Site rules cannot say: {{ notCarriedText() }}.</p>
        }
        @if (loaded(); as file) {
          <div role="region" aria-label="Loaded policy file">
            @if (loadedChanges().length) {
              <p>Using this file would change:</p>
              <ul>
                @for (change of loadedChanges(); track change) { <li>{{ change }}</li> }
              </ul>
            } @else {
              <p>This file holds the rules you already have.</p>
            }
            @if (file.accountProblems.length) {
              <p>A Keynest account cannot hold these rules as they are: {{ problemsText() }}. Edit the file and load it again.</p>
            } @else {
              <p>Nothing changes until you save.</p>
              <button mat-stroked-button type="button" (click)="useLoaded()">Use these rules</button>
            }
            <button mat-stroked-button type="button" (click)="loaded.set(null)">Discard file</button>
          </div>
        }
      </section>
    }
  `,
})
export class PasswordPolicySettingsComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly destroyRef = inject(DestroyRef);
  private readonly url = `${inject(API_BASE_URL)}/account/password-policy`;
  readonly error = signal('');
  readonly status = signal('');
  readonly saving = signal(false);
  readonly converting = signal(false);
  /** ADR-0039 §1: the impact check's answer in words, and whether one is counting. */
  readonly impact = signal('');
  readonly checking = signal(false);
  private readonly dialogs = inject(MatDialog);
  private unlockDialog?: MatDialogRef<UnlockRevealsDialogComponent, boolean>;
  readonly siteRules = signal<string | null>(null);
  /** ADR-0030 §3: listed sites' own rules apply to their Vault items; on unless the account turned it off. */
  readonly siteRulesOn = signal(true);
  readonly switching = signal(false);
  readonly switchStatus = signal('');
  readonly notCarried = signal<string[]>([]);
  readonly loaded = signal<ConvertedPolicy | null>(null);
  readonly loadedChanges = signal<string[]>([]);
  readonly options = [
    { key: 'requireLower', label: 'Lowercase letters' }, { key: 'requireUpper', label: 'Uppercase letters' },
    { key: 'requireDigit', label: 'Numbers' }, { key: 'requireSymbol', label: 'Symbols' },
  ] as const;
  readonly classes = classOptions;
  rules: Rules | null = null;
  /** The session this form belongs to; a browser-session marker changes when another tab switches accounts. */
  private readonly session = this.auth.token();
  private load?: Subscription;
  private write?: Subscription;
  private convert?: Subscription;
  private toggle?: Subscription;
  private preview?: Subscription;
  mode = 'default';
  blocked = '';
  repetitions = false;
  limitCharacters = false;
  allowedClasses: Record<CharacterClassName, boolean> = { lower: true, upper: true, digit: true, special: true };
  customCharacters = '';
  requiredGroups: SetMember[][] = [];

  constructor() {
    // Never show or save one account's rules under another session (cross-tab sign-out and sign-in, #437 review).
    effect(() => {
      if (this.auth.token() === this.session) return;
      this.load?.unsubscribe();this.write?.unsubscribe();this.convert?.unsubscribe();this.toggle?.unsubscribe();this.preview?.unsubscribe();
      this.checking.set(false);this.impact.set('');
      this.switching.set(false);this.switchStatus.set('');
      this.rules = null;this.blocked = '';this.repetitions = false;this.mode = 'default';
      this.requiredGroups = [];this.customCharacters = '';this.limitCharacters = false;
      this.siteRules.set(null);this.notCarried.set([]);this.loaded.set(null);this.loadedChanges.set([]);
      this.saving.set(false);this.converting.set(false);this.status.set('');
      this.error.set('Your session changed. Close this section and open it again.');
    });
    this.load = this.http.get<AccountPolicy>(this.url, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (policy) => { if (this.current()) this.accept(policy); },
        error: () => { if (this.current()) this.error.set('Could not load your password policy. Close this section and try again.'); },
      });
  }

  private current(): boolean { return !!this.session && this.auth.token() === this.session; }

  requiredGroupsText(): string { return this.requiredGroups.map((group) => describeSet(group)).join('; '); }
  notCarriedText(): string { return this.notCarried().map(fieldLabel).join(', '); }
  problemsText(): string { return (this.loaded()?.accountProblems ?? []).map(fieldLabel).join(', '); }

  private blockedList(): string[] { return this.blocked.split(',').map(word => word.trim()).filter(Boolean); }

  private characterSets(): CharacterSets | null {
    if (!this.limitCharacters) return null;
    const allowed: SetMember[] = classOptions.filter(({ key }) => this.allowedClasses[key]).map(({ key }) => key);
    const custom = [...new Set(this.customCharacters)].join('');
    if (custom) allowed.push({ custom });
    return this.requiredGroups.length ? { allowed, required: this.requiredGroups } : { allowed };
  }

  /** The form's rules as the body that saving sends, or null with the reason shown. */
  private draft(): object | null {
    if (!this.rules) return null;
    if (this.mode === 'custom') {
      const characterSets = this.characterSets();
      if (characterSets && !characterSets.allowed.length) {
        this.error.set('Choose at least one kind of allowed character, or allow any character.');
        return null;
      }
      const maxConsecutive = this.rules.maxConsecutive || null;
      return { mode: 'custom', rules: { ...this.rules, bannedSubstrings: this.blockedList(),
        bannedRegexes: this.repetitions ? ['(.)\\1{3,}'] : [], characterSets, maxConsecutive } };
    }
    if (this.mode === 'length-blocklist') return { mode: 'length-blocklist', bannedSubstrings: this.blockedList() };
    return { mode: 'default' };
  }

  save(): void {
    if (!this.rules || this.saving() || this.checking() || !this.current()) return;
    this.error.set('');
    this.status.set('');
    const body = this.draft();
    if (!body) return;
    this.impact.set('');
    this.saving.set(true);
    this.write = this.http.put<AccountPolicy>(this.url, body, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.saving.set(false)))
      .subscribe({
        next: (policy) => { if (!this.current()) return;this.accept(policy); this.siteRules.set(null);this.notCarried.set([]);
          this.status.set('Password policy saved. Reload any open password forms.'); },
        error: (failed) => { const { status } = failed;if (this.current()) this.error.set(this.failures.stale(failed) ?? (status === 401 ? 'Your session expired. Sign in again.'
          : status === 403 ? 'This request was refused. Reload the page and try again.'
          : 'Could not save the policy. Use lengths from 8 to 128, at most 20 blocked strings of 64 characters each, a run limit from 1 to 16, and allowed characters that every required group can use.')); },
      });
  }

  /**
   * ADR-0039 §1: how many items the rules in the form would fail, without saving them. In a browser session each check
   * counts as a reveal, so after a few in a row Keynest asks for the account password, as it does for reveals.
   */
  checkImpact(): void {
    if (!this.rules || this.saving() || this.checking() || !this.current()) return;
    this.error.set('');
    const body = this.draft();
    if (!body) return;
    this.impact.set('Still counting…');
    this.checking.set(true);
    this.preview = this.http.post<PolicyImpact>(`${this.url}/preview`, body, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.checking.set(false)))
      .subscribe({
        next: (impact) => { if (this.current()) this.impact.set(impactSummary(impact)); },
        error: (failure) => {
          if (!this.current()) return;
          this.impact.set('');
          if (failure?.status === 403 && failure.error?.error === 'reveal_unlock_required' && this.auth.browserCookie) {
            // This check is over, so the one that runs after the unlock isn't turned away as still running.
            this.checking.set(false);
            this.askToUnlock();
            return;
          }
          this.error.set(this.failures.stale(failure) ?? (failure?.status === 401 ? 'Your session expired. Sign in again.'
            : failure?.status === 429 ? 'Keynest is already checking your passwords. Try again in a few seconds.'
            : failure?.status === 400 ? 'Keynest can’t check these rules. Use lengths from 8 to 128, at most 20 blocked strings of 64 characters each, no more than 16 of the same character in a row, and allowed characters that include every character you require.'
            : failure?.status === 403 ? 'This request was refused. Reload the page and try again.'
            : 'Could not check the impact. Try again.'));
        },
      });
  }

  private askToUnlock(): void {
    if (this.unlockDialog) return;
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
    const dialog = this.dialogs.open(UnlockRevealsDialogComponent, {
      width: '32rem', maxWidth: 'calc(100vw - 2rem)', ariaLabelledBy: 'unlock-reveals-title', restoreFocus: true,
      enterAnimationDuration: reduced ? 0 : 180, exitAnimationDuration: reduced ? 0 : 160,
      data: { reason: 'impact' },
    });
    this.unlockDialog = dialog;
    dialog.afterClosed().pipe(takeUntilDestroyed(this.destroyRef)).subscribe(confirmed => {
      if (this.unlockDialog === dialog) this.unlockDialog = undefined;
      if (confirmed === true && this.current()) this.checkImpact();
    });
  }

  /** Turns listed sites' own rules on or off at once; the form's unsaved rule edits stay as they are. */
  switchSiteRules(on: boolean): void {
    if (this.switching() || this.saving() || !this.rules || !this.current()) return;
    const before = this.siteRulesOn();
    this.siteRulesOn.set(on);
    this.error.set('');
    this.switchStatus.set('');
    this.switching.set(true);
    this.toggle = this.http.put<AccountPolicy>(this.url, { siteRules: on }, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.switching.set(false)))
      .subscribe({
        next: (policy) => {
          if (!this.current()) return;
          this.siteRulesOn.set(policy.siteRules !== false);
          this.switchStatus.set(this.siteRulesOn() ? 'Websites’ own rules are on.' : 'Websites’ own rules are off. Your rules apply to every item.');
        },
        error: (failed) => {
          const { status } = failed;
          if (!this.current()) return;
          this.siteRulesOn.set(before);
          this.error.set(this.failures.stale(failed) ?? (status === 401 ? 'Your session expired. Sign in again.'
            : status === 403 ? 'This request was refused. Reload the page and try again.'
            : 'Could not change this setting. Try again.'));
        },
      });
  }

  /** The saved rules as a policy file, downloaded by the browser. */
  download(): void {
    this.runConvert({}, (result) => {
      if (!result.policyFile) {
        this.error.set('These rules have no policy file form: policy files allow an expiry of at most 3650 days.');
        return;
      }
      const link = document.createElement('a');
      const url = URL.createObjectURL(new Blob([result.policyFile], { type: 'application/json' }));
      link.href = url;
      link.download = 'keynest-password-policy.json';
      link.click();
      URL.revokeObjectURL(url);
      this.status.set('Policy file downloaded.');
    });
  }

  /** The saved rules as a site rules string, copied to the clipboard and shown. */
  copySiteRules(): void {
    this.runConvert({}, (result) => {
      this.siteRules.set(result.siteRules);
      this.notCarried.set(result.notCarried);
      if (!result.siteRules) {
        this.error.set('These rules need more required groups than site rules can hold.');
        return;
      }
      const text = result.siteRules;
      navigator.clipboard.writeText(text).then(
        () => { if (this.current() && this.siteRules() === text) this.status.set('Site rules copied.'); },
        () => { if (this.current() && this.siteRules() === text) this.status.set('Select and copy the site rules below.'); });
    });
  }

  /** Reads a chosen policy file and shows what using it would change; nothing is saved here. */
  loadFile(event: Event): void {
    const input = event.target as HTMLInputElement;
    const file = input.files?.[0];
    input.value = '';
    if (!file || !this.current()) return;
    this.loaded.set(null);
    if (file.size > maxPolicyFileBytes) {
      this.error.set('Policy files can be at most 16 KB.');
      return;
    }
    void file.text().then((policyFile) => {
      if (!this.current()) return;
      this.runConvert({ policyFile }, (result) => {
        this.loaded.set(result);
        this.loadedChanges.set(this.rules ? ruleChanges(this.rules, result.rules) : []);
      }, 'Could not read that policy file. Check that it is a Keynest policy file of version 1 or 2.');
    }, () => { if (this.current()) this.error.set('Could not read that file.'); });
  }

  /** Puts the loaded file's rules in the form as custom rules, to save or change first. */
  useLoaded(): void {
    const result = this.loaded();
    if (!result || result.accountProblems.length) return;
    this.accept({ id: 'loaded', mode: 'custom', rules: result.rules });
    this.loaded.set(null);
    this.status.set('Rules from the file are in the form. Save to use them.');
  }

  private runConvert(body: object, next: (result: ConvertedPolicy) => void,
    failure = 'Could not convert your rules. Try again.'): void {
    if (this.converting() || !this.current()) return;
    this.error.set('');
    this.status.set('');
    this.converting.set(true);
    this.convert = this.http.post<ConvertedPolicy>(`${this.url}/convert`, body, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.converting.set(false)))
      .subscribe({
        next: (result) => { if (this.current()) next(result); },
        error: (failed) => { const { status } = failed;if (this.current()) this.error.set(this.failures.stale(failed) ?? (status === 401 ? 'Your session expired. Sign in again.'
          : status === 403 ? 'This request was refused. Reload the page and try again.' : failure)); },
      });
  }

  private accept(policy: AccountPolicy): void {
    this.rules = { ...policy.rules };
    // A switch change in flight decides the switch; a rules save answered meanwhile does not undo it.
    if (policy.siteRules !== undefined && !this.switching()) this.siteRulesOn.set(policy.siteRules);
    this.mode = policy.mode ?? (policy.id === 'keynest.default.v1' ? 'default' : 'custom');
    this.blocked = policy.rules.bannedSubstrings.join(', ');
    this.repetitions = Boolean(policy.rules.bannedRegexes?.length);
    const sets = policy.rules.characterSets;
    this.limitCharacters = !!sets;
    this.allowedClasses = { lower: false, upper: false, digit: false, special: false };
    this.customCharacters = '';
    for (const member of sets?.allowed ?? []) {
      if (typeof member === 'string') this.allowedClasses[member] = true;
      else this.customCharacters += member.custom;
    }
    if (!sets) this.allowedClasses = { lower: true, upper: true, digit: true, special: true };
    this.requiredGroups = sets?.required ?? [];
  }
}
