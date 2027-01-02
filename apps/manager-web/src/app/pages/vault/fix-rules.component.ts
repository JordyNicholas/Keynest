import { afterNextRender, Component, DestroyRef, effect, ElementRef, inject, Injector, input, model, output, signal, untracked, viewChild } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { HttpClient } from '@angular/common/http';
import { MatButtonModule } from '@angular/material/button';
import { finalize, Subscription } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { SessionFailures } from '../session-failure';
import { SHORT_PASSWORD_FLOOR } from './rules-suggestion';
import { correctionChanges, correctionFailure, gaveWayLines, neededLabels, Needed, NOTHING_SAID, Refused, refusedLabels, RulesCorrection, SiteSaid, siteSaidError, stated, stillFits, SYMBOLS_MAX_LENGTH, weakerThanAccount } from './fix-rules';

/** A correction as the page shows it. */
type Shown = { rules: string; changed: boolean; changes: string[]; gaveWay: string[]; weaker: string[]; short: boolean; fits: boolean };

/**
 * ADR-0046 §2: the owner says what the website complained about when it refused a password, and Keynest adds it to the
 * item's own rules. No AI. Nothing applies until **Use these rules for this item**, which hands the rules to the editor.
 */
@Component({
  selector: 'kn-fix-rules',
  imports: [MatButtonModule],
  templateUrl: './fix-rules.component.html',
  styleUrls: ['../page-shared.css', './fix-rules.component.css'],
})
export class FixRulesComponent {
  /** The item's own rules as its form has them, or null when it has none. */
  readonly current = input<string | null>(null);
  /** Why the rules of this item can't be corrected, in words, or null. */
  readonly unavailable = input<string | null>(null);
  /** The password in the form at the moment it is asked for; it is tested here and never sent. */
  readonly password = input<() => string>(() => '');
  /** The editor holds rules that the owner hasn't chosen to use yet; a correction leaves them out and replaces them. */
  readonly unconfirmed = input(false);
  readonly disabled = input(false);
  readonly open = model(false);
  /** The owner chose to use these corrected rules. */
  readonly use = output<string>();

  readonly needed = neededLabels;
  readonly refused = refusedLabels;
  readonly maxSymbols = SYMBOLS_MAX_LENGTH;
  readonly said = signal<SiteSaid>(NOTHING_SAID);
  readonly working = signal(false);
  readonly error = signal<string | null>(null);
  readonly result = signal<Shown | null>(null);

  private readonly title = viewChild.required<ElementRef<HTMLElement>>('title');
  private readonly card = viewChild<ElementRef<HTMLElement>>('card');
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly api = inject(API_BASE_URL);
  private readonly injector = inject(Injector);
  private readonly destroyRef = inject(DestroyRef);
  private request?: Subscription;

  constructor() {
    // A correction belongs to the rules it started from.
    effect(() => { this.current();untracked(() => this.forget()); });
  }

  /** Opens the part and takes the owner to it. */
  show(): void {
    this.open.set(true);
    afterNextRender(() => this.title().nativeElement.focus(), { injector: this.injector });
  }

  has(list: 'needs' | 'refuses', id: string): boolean {
    return (this.said()[list] as readonly string[]).includes(id);
  }

  tick(list: 'needs' | 'refuses', id: Needed | Refused, on: boolean): void {
    const others = (this.said()[list] as readonly string[]).filter((other) => other !== id);
    this.change({ [list]: on ? [...others, id] : others });
  }

  change(part: Partial<SiteSaid> | Record<string, unknown>): void {
    this.said.update((said) => ({ ...said, ...part }) as SiteSaid);
    this.forget();
  }

  /** Takes the owner to the result, unless they have already gone to another control, such as the new password. */
  private showResult(): void {
    afterNextRender(() => {
      const active = document.activeElement;
      const part = this.title().nativeElement.parentElement;
      if (!active || active === document.body || part?.contains(active)) this.card()?.nativeElement.focus();
    }, { injector: this.injector });
  }

  /** Drops a result, or an answer on its way, that no longer belongs to what the form says. */
  private forget(): void {
    this.request?.unsubscribe();
    this.result.set(null);
    this.error.set(null);
  }

  /** Enter in a field corrects the rules; the field stands inside the item's own form, which Enter would save. */
  enter(event: Event): void {
    if ((event.target as HTMLElement).tagName !== 'INPUT') return;
    event.preventDefault();
    this.correct();
  }

  correct(): void {
    if (this.working() || this.disabled()) return;
    this.forget();
    const problem = siteSaidError(this.said());
    if (problem) { this.error.set(problem);return; }
    const session = this.auth.token();
    const itemRules = this.current();
    const body = { ...(itemRules ? { itemRules } : {}), stated: stated(this.said()) };
    this.working.set(true);
    this.request = this.http.post<RulesCorrection>(`${this.api}/vault/item-rules/correct`, body, { headers: this.auth.authHeaders() })
      .pipe(takeUntilDestroyed(this.destroyRef), finalize(() => this.working.set(false)))
      .subscribe({
        next: (answer) => {
          if (this.auth.token() !== session) return;
          this.result.set({ rules: answer.rules, changed: answer.changed, changes: correctionChanges(answer),
            gaveWay: gaveWayLines(answer), weaker: weakerThanAccount(answer),
            short: (answer.after.minLength ?? 1) < SHORT_PASSWORD_FLOOR, fits: answer.changed && stillFits(this.password()(), answer) });
          this.showResult();
        },
        error: (failure) => {
          if (this.auth.token() !== session) return;
          this.error.set(this.failures.stale(failure) || correctionFailure(failure?.status ?? 0, failure?.error?.violations?.[0]));
        },
      });
  }

  useRules(): void {
    const result = this.result();
    if (!result || this.disabled()) return;
    this.said.set(NOTHING_SAID);
    this.forget();
    this.open.set(false);
    this.use.emit(result.rules);
  }
}
