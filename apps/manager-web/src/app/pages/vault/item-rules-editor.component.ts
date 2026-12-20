import { Component, computed, effect, input, model, output, signal, untracked } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { CompanionReading, itemRulesInputError, itemRulesMessage, normalizeItemRules } from './item-rules';
import { SiteRulesLookup, siteRulesDifferences } from './site-rules';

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
  imports: [MatButtonModule],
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
               maxlength="4096" [value]="text()" [disabled]="disabled()" (input)="edited($any($event.target).value)" />
      </label>
      <p class="hint">For a website that isn’t on the shared list of site rules. Write them in the Password Rules
        language, for example <code>minlength: 8; maxlength: 12; required: lower; required: digit; allowed: ascii-printable;</code></p>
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

  constructor() {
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

  stop(): void {
    this.confirmed.set(null);
    this.stopped.emit();
  }
}
