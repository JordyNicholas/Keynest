import { HttpClient } from '@angular/common/http';
import { Component, ElementRef, Injector, OnDestroy, afterNextRender, computed, effect, inject, input, output, signal, untracked, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { Subscription, defer, finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { ProviderKeyInputDirective } from '../../ui/provider-key-input.directive';
import { SavedAiKeys, savedKeyFailure } from '../ai-keys/saved-ai-keys';
import { SavedKeyNoteComponent } from '../ai-keys/saved-key-note.component';
import { AiProviderNoticeComponent } from '../ai-provider-notice.component';
import { AiProviders } from '../ai-providers';
import { SessionFailures } from '../session-failure';
import { SiteSaid } from './fix-rules';
import { ERROR_TEXT_MAX_LENGTH, ErrorReading, errorTextProblem, nothingRead, readErrorFailure, saidFrom } from './read-error';

/**
 * ADR-0046 §4: the owner pastes what a website said, the chosen AI provider reads it, and what it read fills the form of
 * **Fix the rules**. Only the pasted text goes out. This part doesn't know the item's rules, so it can't send them.
 */
@Component({
  selector: 'kn-read-error',
  imports: [AiProviderNoticeComponent, MatButtonModule, ProviderKeyInputDirective, SavedKeyNoteComponent],
  templateUrl: './read-error.component.html',
  styleUrls: ['../page-shared.css', './read-error.component.css'],
})
export class ReadErrorComponent implements OnDestroy {
  /** The form's password and username at the moment of reading: text that holds either is refused here, and never sent. */
  readonly secrets = input<() => readonly string[]>(() => []);
  readonly disabled = input(false);
  /** What the provider read, and the provider's name. */
  readonly filled = output<{ said: SiteSaid; by: string }>();
  /** A reading is on its way, so an older result no longer belongs to what the page shows. */
  readonly started = output<void>();

  readonly ai = inject(AiProviders);
  readonly savedKeys = inject(SavedAiKeys);
  readonly maxText = ERROR_TEXT_MAX_LENGTH;
  readonly asking = signal(false);
  readonly error = signal<string | null>(null);
  readonly busy = computed(() => this.disabled() || this.asking() || this.savedKeys.asking());
  readonly providerName = computed(() => this.ai.chosen()?.name ?? 'the AI provider');
  private readonly another = signal(false);
  readonly savedKey = computed(() => (this.another() ? null : this.savedKeys.forChosen()));

  private readonly box = viewChild<ElementRef<HTMLTextAreaElement>>('box');
  private readonly aiKey = viewChild<ElementRef<HTMLInputElement>>('aiKey');
  private readonly ask = viewChild('ask', { read: ElementRef });
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly injector = inject(Injector);
  private request?: Subscription;

  constructor() {
    // Another provider, chosen here or elsewhere on the page: a key typed for the first one must not go to it.
    let provider: string | undefined;
    effect(() => {
      const id = this.ai.chosen()?.id;
      if (id === provider) return;
      provider = id;
      untracked(() => { this.another.set(false);this.clearKey();this.error.set(null); });
    });
  }

  ngOnDestroy(): void { this.clear(); }

  /** One request with the text in the box. A key given for it is cleared at once. */
  read(): void {
    if (this.busy()) return;
    const usesSaved = this.savedKey() !== null;
    const provider = this.ai.chosen();
    // None for a server the operator set to need none (ADR-0042 §4).
    const key = usesSaved ? null : provider?.needsKey === false ? undefined : this.aiKey()?.nativeElement.value ?? '';
    this.clearKey();
    const text = this.box()?.nativeElement.value ?? '';
    const name = this.providerName();
    const problem = errorTextProblem(text, this.secrets()());
    if (problem) { this.error.set(problem);return; }
    if (!provider) { this.error.set('Choose an AI provider first.');return; }
    if (typeof key === 'string' && !/^[\x21-\x7e]{1,4096}$/.test(key)) { this.error.set(`Enter the ${name} API key without spaces.`);return; }
    this.error.set(null);
    const session = this.auth.token();
    const send = () => defer(() => {
      // Only now: closing the question about a saved key leaves the page as it was.
      this.started.emit();
      this.asking.set(true);
      const headers = this.auth.authHeaders();
      const body = { providerId: provider.id, text };
      return this.http.post<ErrorReading>(`${this.api}/ai/rules/read-error`, key === null ? { ...body, savedKey: true } : body,
        { headers: key == null ? headers : headers.set('X-Keynest-AI-Key', key) });
    });
    this.request = (usesSaved ? this.savedKeys.use(send) : send()).pipe(finalize(() => this.asking.set(false))).subscribe({
      next: (answer) => {
        if (this.auth.token() !== session) return;
        if (!answer.found || !answer.stated) { this.error.set(nothingRead(answer.reason, name));return; }
        this.filled.emit({ said: saidFrom(answer.stated), by: name });
      },
      error: (failure) => {
        if (this.auth.token() !== session) return;
        const code = failure?.error?.error;
        this.error.set(this.failures.stale(failure) || (usesSaved && savedKeyFailure(code, name))
          || readErrorFailure(failure?.status ?? 0, code, name));
      },
    });
  }

  useAnotherKey(): void {
    this.another.set(true);
    afterNextRender(() => this.aiKey()?.nativeElement.focus(), { injector: this.injector });
  }

  useSavedKey(): void {
    this.another.set(false);
    afterNextRender(() => (this.ask()?.nativeElement as HTMLElement | undefined)?.focus(), { injector: this.injector });
  }

  /** Drops an answer on its way: the owner went on by hand, and it would replace what they entered. */
  cancel(): void {
    this.request?.unsubscribe();
    this.error.set(null);
  }

  /** Forgets the text, the key and an answer on its way. */
  clear(): void {
    this.cancel();
    this.clearKey();
    const box = this.box()?.nativeElement;
    if (box) box.value = '';
  }

  private clearKey(): void {
    const field = this.aiKey()?.nativeElement;
    if (field) field.value = '';
  }
}
