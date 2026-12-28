import { Component, DestroyRef, computed, effect, inject, input, model, output, signal, untracked } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Subscription, finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { MatButtonModule } from '@angular/material/button';
import { CompanionReading, itemRulesInputError, itemRulesMessage, normalizeItemRules } from './item-rules';
import { SiteRulesLookup, siteRulesDifferences } from './site-rules';
import { freeTierNote } from '../ai-providers';
import { ProviderKeyInputDirective } from '../../ui/provider-key-input.directive';
import { RulesSuggestion, SUGGEST_TEXT_MAX_LENGTH, SuggestionNotes, suggestTextError, suggestionFailure, suggestionNotes } from './rules-suggestion';

/** Why confirmed rules do not apply, by the server's answer (ADR-0032 §4). */
const notApplied: Partial<Record<SiteRulesLookup['status'], string>> = {
  LISTED_SITE_WINS: 'item_rules.listed_site',
  SWITCHED_OFF: 'item_rules.switched_off',
  NO_HTTPS_ADDRESS: 'item_rules.needs_https',
  CANNOT_APPLY: 'item_rules.cannot_apply',
};

/**
 * An owner's own password rules for one website-password item (ADR-0032 §4). Shows what the browser companion read
 * from a page, lets the owner type or paste rules, and applies them only when the owner presses
 * **Use these rules for this item**. `confirmed` is the string the owner confirmed, or null.
 */
@Component({
  selector: 'kn-item-rules-editor',
  imports: [MatButtonModule, ProviderKeyInputDirective],
  template: `
    <details class="item-rules" [open]="open()" (toggle)="toggled($event)">
      <summary>This website’s own password rules</summary>
      @if (reading(); as page) {
        <div class="companion-reading" role="note">
          @if (otherPage()) {
            <p><strong>This reading is from {{ page.origin }}, not from the website address in the form.</strong></p>
          }
          <p>The Keynest companion read these rules from {{ page.origin }}. Nothing applies until you choose
            <strong>Use these rules for this item</strong>.</p>
          @if (page.fields.length > 1) {
            <fieldset class="field-choice">
              <legend>The page has more than one password field. Which one is this login’s?</legend>
              @for (field of page.fields; track $index) {
                <label class="checkbox"><input type="radio" name="companionField" [value]="$index" [disabled]="disabled()"
                       (change)="pick(field.rules)" />{{ field.form ? 'Form ' + field.form : 'Password field ' + ($index + 1) }}:
                  <code>{{ field.rules }}</code></label>
              }
            </fieldset>
          }
        </div>
      }
      <label>Password rules for this item
        <input type="text" name="itemRules" spellcheck="false" autocomplete="off" autocapitalize="none" autocorrect="off"
               maxlength="4096" [value]="text()" [disabled]="disabled()" (input)="typed($any($event.target).value)" />
      </label>
      <p class="hint">For a website that isn’t on the shared list of site rules. Write them in the Password Rules
        language, for example <code>minlength: 8; maxlength: 12; required: lower; required: digit; allowed: ascii-printable;</code></p>
      @if (suggestion.offered()) {
        <div class="rules-suggest" role="group" aria-labelledby="rules-suggest-heading">
          <p id="rules-suggest-heading"><strong>Suggest from the site’s text</strong></p>
          <label>The website’s password rules, as its page shows them
            <textarea name="siteText" rows="4" spellcheck="false" [attr.maxlength]="maxText" [value]="siteText()"
                      [disabled]="disabled() || suggesting()" (input)="siteTextEdited($any($event.target).value)"></textarea>
          </label>
          @if (suggestion.providers().length > 1) {
            <label>AI provider
              <select name="aiProvider" [disabled]="disabled() || suggesting()" (change)="suggestion.choose($any($event.target).value); aiKey.value = ''">
                @for (option of suggestion.providers(); track option.id) {
                  <option [value]="option.id" [selected]="option.id === suggestion.provider()?.id">{{ option.name }}</option>
                }
              </select>
            </label>
          }
          <label>{{ providerName() }} API key
            <input #aiKey knProviderKey form="" name="aiKey" [disabled]="disabled() || suggesting()" />
          </label>
          <p class="hint">Only the text above goes to {{ providerName() }}, with your key, including anything it says, such
            as the site’s name. Not this item’s name, address, username or password.</p>
          @if (freeTier(); as note) { <p class="hint">{{ note }}</p> }
          <button type="button" mat-stroked-button [disabled]="disabled() || suggesting()" (click)="suggest(aiKey)">Suggest rules</button>
          <p role="status">{{ suggesting() ? 'Asking ' + providerName() + '…' : '' }}</p>
          @if (suggestError(); as message) { <p class="item-rules-error" role="alert">{{ message }}</p> }
          @if (notes(); as found) {
            <div class="item-rules-applied" role="status">
              <p>Keynest put these rules in the field above. Nothing applies until you choose
                <strong>Use these rules for this item</strong>.</p>
              @if (found.lines.length) { <ul>@for (line of found.lines; track line) { <li>{{ line }}</li> }</ul> }
              @if (found.weaker.length) { <p>Weaker than your account rules: {{ found.weaker.join(', ') }}.</p> }
              @if (found.notCarried.length) { <p>Password Rules can’t say: {{ found.notCarried.join(', ') }}.</p> }
              @if (found.short) { <p><strong>These rules allow passwords shorter than 8 characters.</strong> Check them
                against the website before you use them.</p> }
            </div>
          }
        </div>
      }
      <div class="row">
        @if (confirmed() && confirmed() === normalized()) {
          <button type="button" mat-stroked-button [disabled]="disabled()" (click)="stop()">Stop using these rules</button>
        } @else {
          <button type="button" mat-stroked-button [disabled]="disabled() || !normalized()" (click)="use()">Use these rules for this item</button>
        }
      </div>
      @if (inputError(); as message) { <p class="item-rules-error" role="alert">{{ message }}</p> }
      @if (refused(); as message) { <p class="item-rules-error" role="alert">{{ message }}</p> }
      @if (confirmed() && lookup(); as answer) {
        @if (answer.status === 'ITEM_RULES') {
          <div class="item-rules-applied" role="status">
            <p>Keynest uses these rules for this item instead of your account rules.</p>
            @if (differences().length) {
              <p>Compared with your account rules:</p>
              <ul>@for (line of differences(); track line) { <li>{{ line }}</li> }</ul>
            }
            @if (weaker()) {
              <p>Some of these are weaker than your account rules, because the website does not accept more.</p>
            }
          </div>
        } @else if (reason(); as message) {
          <p role="status">{{ message }}</p>
        }
      }
    </details>
  `,
  styles: `
    .item-rules { margin: 0.5rem 0; }
    .item-rules summary { cursor: pointer; }
    .companion-reading, .item-rules-applied { border-left: 3px solid var(--kn-color-info); padding: 0.25rem 0 0.25rem 0.75rem; }
    .companion-reading p, .item-rules-applied p, .hint { margin: 0.25rem 0; }
    .item-rules-applied ul { margin: 0.25rem 0; padding-left: 1.25rem; }
    .hint { font-size: 0.875rem; color: var(--kn-color-muted); }
    .field-choice { border: 0; padding: 0; margin: 0.25rem 0; }
    code { overflow-wrap: anywhere; }
    .item-rules-error { color: var(--kn-color-danger); margin: 0.25rem 0; }
    .checkbox { display: block; }
    .rules-suggest { border-left: 3px solid var(--kn-color-muted); padding: 0.25rem 0 0.25rem 0.75rem; margin: 0.5rem 0; }
    .rules-suggest textarea { width: 100%; }
  `,
})
export class ItemRulesEditorComponent {
  readonly lookup = input<SiteRulesLookup | null>(null);
  readonly reading = input<CompanionReading | null>(null);
  readonly disabled = input(false);
  /** A message for rules the server refused, from the form that sent them. */
  readonly refused = input<string | null>(null);
  readonly confirmed = model<string | null>(null);
  /** The item's address in the form, to say when a page reading comes from another site. */
  readonly url = input('');
  /**
   * ADR-0039 §2 step 3: the form's password and username at the moment of sending, so pasted text that contains either
   * is refused in the browser. On rotation the saved password isn't in the page, so only the new one is given.
   */
  readonly secrets = input<() => readonly string[]>(() => []);
  /** The owner pressed **Stop using these rules**. */
  readonly stopped = output<void>();
  readonly text = signal('');
  readonly inputError = signal<string | null>(null);
  private readonly userOpened = signal(false);
  readonly open = computed(() => this.userOpened() || Boolean(this.reading()) || Boolean(this.confirmed()));
  readonly otherPage = computed(() => {
    const page = this.reading();
    const url = this.url().trim();
    if (!page || !url) return false;
    try {
      return new URL(/^[a-z][a-z0-9+.-]*:/i.test(url) ? url : `https://${url}`).origin !== page.origin;
    } catch {
      return false;
    }
  });
  readonly normalized = computed(() => normalizeItemRules(this.text()));
  readonly differences = computed(() => {
    const lookup = this.lookup();
    return lookup ? siteRulesDifferences(lookup) : [];
  });
  readonly weaker = computed(() => (this.lookup()?.notKept ?? []).some((field) => field !== 'characterSets'));
  readonly reason = computed(() => {
    const code = notApplied[this.lookup()?.status ?? 'NOT_LISTED'];
    return code ? itemRulesMessage(code) : null;
  });

  readonly suggestion = inject(RulesSuggestion);
  private readonly auth = inject(AuthService);
  private readonly destroyRef = inject(DestroyRef);
  readonly maxText = SUGGEST_TEXT_MAX_LENGTH;
  /** The chosen provider's name for labels, messages and the disclosure line (ADR-0040 §3). */
  readonly providerName = computed(() => this.suggestion.provider()?.name ?? 'AI provider');
  readonly freeTier = computed(() => freeTierNote(this.suggestion.provider(), ', so paste only the site’s public rules.'));
  readonly siteText = signal('');
  readonly suggesting = signal(false);
  readonly suggestError = signal<string | null>(null);
  readonly notes = signal<SuggestionNotes | null>(null);
  private request?: Subscription;

  constructor() {
    // Whether the server offers suggestions is read once per session, when the owner first opens this section.
    effect(() => { if (this.open()) untracked(() => this.suggestion.check()); });
    this.destroyRef.onDestroy(() => this.request?.unsubscribe());
    // The confirmed rules show in the field; a page reading with one field fills it, unconfirmed.
    effect(() => {
      const confirmed = this.confirmed();
      if (confirmed && this.normalized() !== confirmed) this.text.set(confirmed);
    });
    // Only a new reading fills the field, never the owner's own edits.
    effect(() => {
      const page = this.reading();
      untracked(() => {
        if (page && page.fields.length === 1 && !this.confirmed()) this.pick(page.fields[0].rules);
      });
    });
  }

  /** Only the owner's own opening or closing counts: the toggle that the binding causes is ignored. */
  toggled(event: Event): void {
    const open = (event.target as HTMLDetailsElement).open;
    if (open !== this.open()) this.userOpened.set(open);
  }

  pick(rules: string): void {
    this.edited(rules);
  }

  edited(value: string): void {
    this.text.set(value);
    this.inputError.set(null);
    // Rules that differ from the confirmed ones are not confirmed.
    if (this.confirmed() !== null && this.confirmed() !== normalizeItemRules(value)) this.confirmed.set(null);
  }

  use(): void {
    const error = itemRulesInputError(this.text());
    this.inputError.set(error);
    if (!error) this.confirmed.set(this.normalized());
  }

  /** The owner's own typing in the rules field: notes about a suggestion no longer describe it. */
  typed(value: string): void {
    this.notes.set(null);
    this.edited(value);
  }

  siteTextEdited(value: string): void {
    this.siteText.set(value);
    this.suggestError.set(null);
  }

  /** ADR-0039 §2: asks for rules from the pasted text; the answer only fills the field. The key is cleared at once. */
  suggest(keyInput: HTMLInputElement): void {
    if (this.suggesting() || this.disabled()) return;
    const key = keyInput.value;
    keyInput.value = '';
    this.notes.set(null);
    const text = this.siteText();
    const refused = suggestTextError(text, this.secrets()());
    if (refused) { this.suggestError.set(refused);return; }
    if (!/^[\x21-\x7e]{1,4096}$/.test(key)) { this.suggestError.set(`Enter the ${this.providerName()} API key without spaces.`);return; }
    const session = this.auth.token();
    this.suggestError.set(null);
    this.suggesting.set(true);
    this.request = this.suggestion.suggest(text, key)
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.suggesting.set(false)))
      .subscribe({
        next: (answer) => {
          if (this.auth.token() !== session) return;
          if (!answer.found || !answer.rules) {
            this.suggestError.set('Keynest couldn’t turn this text into rules. You can type them instead.');
            return;
          }
          this.edited(answer.rules);
          this.notes.set(suggestionNotes(answer));
        },
        error: (failure) => {
          if (this.auth.token() === session) this.suggestError.set(suggestionFailure(failure?.status ?? 0, failure?.error?.error, this.providerName()));
        },
      });
  }

  stop(): void {
    this.confirmed.set(null);
    this.stopped.emit();
  }
}
