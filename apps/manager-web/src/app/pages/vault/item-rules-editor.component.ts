import { NgTemplateOutlet } from '@angular/common';
import { afterNextRender, Component, DestroyRef, ElementRef, Injector, Signal, computed, effect, inject, input, model, output, signal, untracked, viewChild } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Subscription, defer, finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { MatButtonModule } from '@angular/material/button';
import { CompanionReading, itemRulesInputError, itemRulesMessage, normalizeItemRules } from './item-rules';
import { FixRulesComponent } from './fix-rules.component';
import { SiteRulesLookup, siteRulesDifferences } from './site-rules';
import { SessionFailures } from '../session-failure';
import { AiProviderNoticeComponent } from '../ai-provider-notice.component';
import { SavedAiKeys, savedKeyFailure } from '../ai-keys/saved-ai-keys';
import { SavedKeyNoteComponent } from '../ai-keys/saved-key-note.component';
import { ProviderKeyInputDirective } from '../../ui/provider-key-input.directive';
import { RulesSuggestion, SUGGEST_TEXT_MAX_LENGTH, SuggestionNotes, suggestTextError, suggestionFailure, suggestionNone, suggestionNotes } from './rules-suggestion';

/** Why confirmed rules do not apply, by the server's answer (ADR-0032 §4). */
const notApplied: Partial<Record<SiteRulesLookup['status'], string>> = {
  LISTED_SITE_WINS: 'item_rules.listed_site',
  SWITCHED_OFF: 'item_rules.switched_off',
  NO_HTTPS_ADDRESS: 'item_rules.needs_https',
  CANNOT_APPLY: 'item_rules.cannot_apply',
};

/**
 * An owner's own password rules for one website-password item (ADR-0032 §4). Shows what the browser companion read
 * from a page, or takes the website's rules in two steps: paste them as the website writes them and get them back in
 * plain words (when the server offers suggestions, ADR-0039), or write them as Password Rules text. They apply only when
 * the owner presses **Use these rules for this item**. `confirmed` is the string the owner confirmed, or null; while it
 * is set, the steps are hidden behind **Change the rules**.
 */
@Component({
  selector: 'kn-item-rules-editor',
  imports: [AiProviderNoticeComponent, FixRulesComponent, MatButtonModule, NgTemplateOutlet, ProviderKeyInputDirective, SavedKeyNoteComponent],
  templateUrl: './item-rules-editor.component.html',
  styleUrls: ['../page-shared.css', './item-rules-editor.component.css'],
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
   * is refused in the browser. On rotation the saved password isn't in the page, so only the new one is given. The
   * password comes first: **Fix the rules** tests it against the corrected rules (ADR-0046 §2).
   */
  readonly secrets = input<() => readonly string[]>(() => []);
  /** The owner pressed **Stop using these rules**. */
  readonly stopped = output<void>();
  readonly text = signal('');
  readonly inputError = signal<string | null>(null);
  private readonly userOpened = signal(false);
  /** The owner asked to change confirmed rules, so the steps show again. */
  readonly changing = signal(false);
  /** The saved item's own rules, if any: an edit that isn't confirmed yet can go back to them or stop them. */
  readonly saved = input<string | null>(null);
  private readonly stoppedSaved = signal(false);
  readonly canStop = computed(() => Boolean(this.saved()) && !this.stoppedSaved());
  /** The field holds something other than the saved rules, or they were stopped: nothing is saved yet, so they can return. */
  readonly canKeepSaved = computed(() => Boolean(this.saved()) && (this.stoppedSaved() || this.normalized() !== this.saved()));
  private readonly summary = viewChild.required<ElementRef<HTMLElement>>('summary');
  private readonly inUse = viewChild<ElementRef<HTMLElement>>('inUse');
  private readonly paste = viewChild<ElementRef<HTMLElement>>('paste');
  private readonly check = viewChild<ElementRef<HTMLElement>>('check');
  private readonly firstStep = computed(() => this.paste() ?? this.check());
  private readonly result = viewChild<ElementRef<HTMLElement>>('result');
  private readonly ask = viewChild('ask', { read: ElementRef });
  private readonly aiKey = viewChild<ElementRef<HTMLInputElement>>('aiKey');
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

  private readonly fix = viewChild.required(FixRulesComponent);
  /** ADR-0046 §3: a correction starts from the rules in use: the confirmed ones, or the saved ones while an edit waits. */
  readonly inForce = computed(() => this.confirmed() ?? (this.canStop() ? this.saved() : null));
  /** Why this item's own rules couldn't apply, so there is nothing to correct, or null. */
  readonly cannotFix = computed(() => {
    const lookup = this.lookup();
    if (lookup?.status === 'SWITCHED_OFF') return itemRulesMessage('item_rules.switched_off');
    if (lookup?.site) return `${itemRulesMessage('item_rules.listed_site')} Generator options can still make a shorter or simpler password within them.`;
    if (lookup && lookup.host === null) return itemRulesMessage('item_rules.needs_https');
    return /^https:\/\//i.test(this.url().trim()) ? null : itemRulesMessage('item_rules.needs_https');
  });
  /** Rules in the field that aren't in use: a page reading, a suggestion or the owner's own typing. */
  readonly unconfirmed = computed(() => this.normalized() !== null && this.normalized() !== this.inForce());
  readonly formPassword = (): string => this.secrets()()[0] ?? '';

  readonly suggestion = inject(RulesSuggestion);
  /** The owner's saved keys, shared with the policy explanation (ADR-0041 §9). */
  readonly savedKeys = inject(SavedAiKeys);
  private readonly another = signal(false);
  /** The saved key a suggestion will use, or null when the owner gives one. */
  readonly savedKey = computed(() => (this.another() ? null : this.savedKeys.forChosen()));
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly destroyRef = inject(DestroyRef);
  private readonly injector = inject(Injector);
  readonly maxText = SUGGEST_TEXT_MAX_LENGTH;
  /** The chosen provider's name for labels, messages and the disclosure line (ADR-0040 §3). */
  readonly providerName = computed(() => this.suggestion.provider()?.name ?? 'AI provider');
  readonly siteText = signal('');
  readonly suggesting = signal(false);
  readonly suggestError = signal<string | null>(null);
  readonly notes = signal<SuggestionNotes | null>(null);
  /** The rules text opens for rules that no plain-words summary describes; after that the owner opens or closes it. */
  readonly byHandOpen = signal(false);
  /** Rules were on the form before the server said what it offers: the field stays, even if the owner clears it. */
  private readonly hadText = signal(false);
  readonly ready = computed(() => (this.suggestion.loaded() && this.savedKeys.loaded()) || this.hadText());
  private request?: Subscription;

  constructor() {
    this.focusOnRefusal();
    // Another provider, chosen here or because a key was saved for it: a key typed for the first one must not go to it.
    let provider: string | undefined;
    effect(() => {
      const id = this.suggestion.provider()?.id;
      if (id === provider) return;
      provider = id;
      untracked(() => {
        this.another.set(false);
        const field = this.aiKey()?.nativeElement;
        if (field) field.value = '';
      });
    });
    // Whether the server offers suggestions is read once per session, when the owner first opens this section.
    effect(() => { if (this.open()) untracked(() => { this.suggestion.check();this.savedKeys.loadForUse(); }); });
    this.destroyRef.onDestroy(() => this.request?.unsubscribe());
    // The confirmed rules show in the field; a page reading with one field fills it, unconfirmed.
    effect(() => {
      const confirmed = this.confirmed();
      if (!confirmed) return;
      if (this.normalized() !== confirmed) this.text.set(confirmed);
      this.hadText.set(true);
      this.byHandOpen.set(true);
    });
    // Only a new reading fills the field, never the owner's own edits.
    effect(() => {
      const page = this.reading();
      untracked(() => {
        if (page && page.fields.length === 1 && !this.confirmed()) this.pick(page.fields[0].rules);
      });
    });
  }

  private focusOnRefusal(): void {
    // A refusal can take the rules in use off the page, and the focus with them.
    effect(() => {
      if (!this.refused()) return;
      untracked(() => {
        this.userOpened.set(true);
        const inUse = this.inUse()?.nativeElement;
        if (inUse && inUse === document.activeElement)
          afterNextRender(() => (this.inUse() ?? this.check())?.nativeElement.focus(), { injector: this.injector });
      });
    });
  }

  /** Only the owner's own opening or closing counts: the toggle that the binding causes is ignored. */
  toggled(event: Event): void {
    const open = (event.target as HTMLDetailsElement).open;
    if (open !== this.open()) this.userOpened.set(open);
  }

  pick(rules: string): void {
    this.notes.set(null);
    this.byHandOpen.set(true);
    this.edited(rules);
  }

  edited(value: string): void {
    // Confirmed rules hold the section open; it stays open when an edit unconfirms them.
    this.userOpened.set(true);
    this.text.set(value);
    if (value) this.hadText.set(true);
    this.inputError.set(null);
    // Rules that differ from the confirmed ones are not confirmed.
    if (this.confirmed() !== null && this.confirmed() !== normalizeItemRules(value)) this.confirmed.set(null);
  }

  use(): void {
    const error = itemRulesInputError(this.text());
    this.inputError.set(error);
    if (error) return;
    this.userOpened.set(true);
    this.endSteps();
    this.stoppedSaved.set(false);
    this.confirmed.set(this.normalized());
    this.focusAfterRender(this.inUse);
  }

  /** ADR-0046 §2: opens **Fix the rules** and takes the owner to it. */
  openFix(): void {
    this.userOpened.set(true);
    this.fix().show();
  }

  /** The owner chose the corrected rules: they are in use like any others the owner confirms. */
  useCorrected(rules: string): void {
    this.text.set(rules);
    this.hadText.set(true);
    this.use();
  }

  /** The steps are done with: drops a suggestion still on its way, which would replace the owner's choice, and the key. */
  private endSteps(): void {
    this.request?.unsubscribe();
    const key = this.aiKey()?.nativeElement;
    if (key) key.value = '';
    this.notes.set(null);
    this.suggestError.set(null);
    this.changing.set(false);
  }

  /** Leaves the confirmed rules as they are and hides the steps again. */
  keep(): void {
    this.endSteps();
    this.focusAfterRender(this.inUse);
  }

  /** Goes back from an edit that isn't confirmed to the saved item's own rules. */
  keepSaved(): void {
    this.endSteps();
    this.stoppedSaved.set(false);
    this.inputError.set(null);
    this.confirmed.set(this.saved());
    this.focusAfterRender(this.inUse);
  }

  /** Shows the steps again. The confirmed rules stay in use until the rules text differs from them. */
  change(): void {
    this.userOpened.set(true);
    this.changing.set(true);
    this.focusAfterRender(this.firstStep);
  }

  /** Moves the focus to where the last press leads, because that press removed its own button. */
  private focusAfterRender(target: Signal<ElementRef<HTMLElement> | undefined>): void {
    afterNextRender(() => target()?.nativeElement.focus(), { injector: this.injector });
  }

  /** Takes the owner to the suggested rules, unless they have already gone to another control. */
  private showResult(): void {
    afterNextRender(() => {
      const result = this.result()?.nativeElement;
      const active = document.activeElement;
      if (result && (active?.contains(result) || active === this.ask()?.nativeElement)) result.focus();
    }, { injector: this.injector });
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

  chooseProvider(id: string): void {
    this.suggestion.choose(id);
    this.another.set(false);
    const field = this.aiKey()?.nativeElement;
    if (field) field.value = '';
  }

  useAnotherKey(): void {
    this.another.set(true);
    this.focusAfterRender(this.aiKey);
  }

  useSavedKey(): void {
    this.another.set(false);
    afterNextRender(() => this.ask()?.nativeElement.focus(), { injector: this.injector });
  }

  /**
   * ADR-0039 §2: asks for rules from the pasted text; the answer only fills the field. A key given for this request is
   * cleared at once. With a saved key, the first request of a session asks for a code or a passkey, then goes on.
   */
  suggest(): void {
    if (this.suggesting() || this.savedKeys.asking() || this.disabled()) return;
    const usesSaved = this.savedKey() !== null;
    const keyInput = this.aiKey()?.nativeElement;
    const needsKey = this.suggestion.provider()?.needsKey !== false;
    const key = usesSaved ? null : needsKey ? keyInput?.value ?? '' : undefined;
    if (keyInput) keyInput.value = '';
    // What the owner pressed: the text and the provider can change while Keynest asks who it is.
    const provider = this.suggestion.provider()?.id;
    const name = this.providerName();
    const text = this.siteText();
    const refused = suggestTextError(text, this.secrets()());
    if (refused) { this.suggestError.set(refused);return; }
    if (!provider) { this.suggestError.set('Choose an AI provider first.');return; }
    if (typeof key === 'string' && !/^[\x21-\x7e]{1,4096}$/.test(key)) { this.suggestError.set(`Enter the ${name} API key without spaces.`);return; }
    const session = this.auth.token();
    this.suggestError.set(null);
    const send = () => defer(() => {
      // The last suggestion's rules belong to the last text; without an answer to this one there is nothing to use.
      if (this.notes() && !this.confirmed()) this.text.set('');
      this.notes.set(null);
      this.suggesting.set(true);
      return this.suggestion.suggest(text, key, provider);
    });
    this.request = (usesSaved ? this.savedKeys.use(send) : send())
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.suggesting.set(false)))
      .subscribe({
        next: (answer) => {
          if (this.auth.token() !== session) return;
          if (!answer.found || !answer.rules) {
            this.suggestError.set(suggestionNone(answer.reason, name));
            this.byHandOpen.set(true);
            return;
          }
          this.edited(answer.rules);
          this.notes.set(suggestionNotes(answer));
          this.byHandOpen.set(false);
          this.showResult();
        },
        error: (failure) => {
          if (this.auth.token() !== session) return;
          const code = failure?.error?.error;
          this.suggestError.set(this.failures.stale(failure) || (usesSaved && savedKeyFailure(code, name))
            || suggestionFailure(failure?.status ?? 0, code, name));
          if (code === 'AI_INVALID_OUTPUT') this.byHandOpen.set(true);
        },
      });
  }

  stop(): void {
    this.userOpened.set(true);
    this.endSteps();
    this.stoppedSaved.set(true);
    this.confirmed.set(null);
    this.stopped.emit();
    this.focusAfterRender(this.summary);
  }
}
