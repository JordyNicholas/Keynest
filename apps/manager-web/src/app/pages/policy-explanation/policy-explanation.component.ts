import { HttpClient } from '@angular/common/http';
import { Component, DestroyRef, ElementRef, Injector, afterNextRender, computed, effect, inject, signal, untracked, viewChild } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { Router } from '@angular/router';
import { SessionFailures } from '../session-failure';
import { InlineErrorComponent } from '../inline-error.component';
import { Observable, defer, finalize, Subscription } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { AiProviderNoticeComponent } from '../ai-provider-notice.component';
import { AiProviders } from '../ai-providers';
import { SavedAiKeys, savedKeyFailure } from '../ai-keys/saved-ai-keys';
import { SavedKeyNoteComponent } from '../ai-keys/saved-key-note.component';
import { ProviderKeyInputDirective } from '../../ui/provider-key-input.directive';

@Component({
  selector: 'kn-policy-explanation',
  imports: [AiProviderNoticeComponent, InlineErrorComponent, MatButtonModule, ProviderKeyInputDirective, SavedKeyNoteComponent],
  templateUrl: './policy-explanation.component.html',
  styleUrls: ['../page-shared.css', './policy-explanation.component.css'],
})
export class PolicyExplanationComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly router = inject(Router);
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly destroyRef = inject(DestroyRef);
  private request?: Subscription;

  constructor() {
    this.ai.check();
    this.saved.loadForUse();
    // Another provider, chosen here or because a key was saved for it: a key typed for the first one must not go to it.
    let provider: string | undefined;
    effect(() => {
      const id = this.ai.chosen()?.id;
      if (id === provider) return;
      provider = id;
      untracked(() => {
        this.another.set(false);
        const field = this.keyInput()?.nativeElement;
        if (field) field.value = '';
      });
    });
  }

  /** The owner's saved keys, shared with rule suggestions (ADR-0041 §9). */
  readonly saved = inject(SavedAiKeys);
  private readonly injector = inject(Injector);
  private readonly keyInput = viewChild<ElementRef<HTMLInputElement>>('providerKey');
  private readonly submitButton = viewChild('explainButton', { read: ElementRef });
  private readonly another = signal(false);
  /** The saved key this request will use, or null when the owner gives one. */
  readonly savedKey = computed(() => (this.another() ? null : this.saved.forChosen()));

  /** The providers this server offers and the owner's choice, shared with rule suggestions (ADR-0040 §3). */
  readonly ai = inject(AiProviders);
  readonly providerName = computed(() => this.ai.chosen()?.name ?? 'AI provider');
  readonly policyId = 'keynest.default.v1';
  readonly pending = signal(false);
  readonly error = signal('');

  choose(id: string): void {
    this.ai.choose(id);
    this.another.set(false);
    const field = this.keyInput()?.nativeElement;
    if (field) field.value = '';
  }

  useAnotherKey(): void {
    this.another.set(true);
    afterNextRender(() => this.keyInput()?.nativeElement.focus(), { injector: this.injector });
  }

  useSavedKey(): void {
    this.another.set(false);
    afterNextRender(() => this.submitButton()?.nativeElement.focus(), { injector: this.injector });
  }

  explain(event: Event): void {
    event.preventDefault();
    const session = this.auth.token();
    const provider = this.ai.chosen();
    if (this.pending() || this.saved.asking() || !session || !provider) return;
    const savedKey = this.savedKey();
    let answer: Observable<{ explanation: string }>;
    if (savedKey) {
      answer = this.saved.use(() => this.send({ providerId: provider.id, policyId: this.policyId, savedKey: true }));
    } else if (!provider.needsKey) {
      answer = this.send({ providerId: provider.id, policyId: this.policyId });
    } else {
      const keyInput = this.keyInput()?.nativeElement;
      if (!keyInput?.reportValidity()) return;
      const key = keyInput.value;
      keyInput.value = '';
      if (!/^[\x21-\x7e]{1,4096}$/.test(key)) {
        this.error.set(`Enter the ${provider.name} API key without spaces.`);
        return;
      }
      answer = this.send({ providerId: provider.id, policyId: this.policyId }, key);
    }
    this.error.set('');

    this.request = answer.pipe(
      takeUntilDestroyed(this.destroyRef),
      finalize(() => this.pending.set(false)),
    ).subscribe({
      next: ({ explanation }) => {
        if (this.auth.token() !== session) return;
        void this.router.navigate(['/tools'], {
          queryParams: { tool: 'check' },
          fragment: 'why-these-rules',
          info: { policyExplanation: explanation },
        });
      },
      error: (failure) => {
        if (this.auth.token() !== session) return;
        const { error } = failure;
        const stale = this.failures.stale(failure);
        if (stale) { this.error.set(stale);return; }
        const refused = savedKey && savedKeyFailure(error?.error, provider.name);
        if (refused) { this.error.set(refused);return; }
        switch (error?.error) {
          case 'AI_CREDENTIAL_REQUIRED':
          case 'AI_CREDENTIAL_INVALID':
          case 'AI_PROVIDER_AUTH_FAILED':
            this.error.set(`${provider.name} did not accept this key. Enter a valid key with access to the configured model.`);
            break;
          case 'AI_RATE_LIMITED':
          case 'AI_CAPACITY_LIMITED':
            this.error.set('Too many AI requests right now, or your key’s quota with the provider is used up. Try again later.');
            break;
          case 'AI_PROVIDER_UNSUPPORTED':
            this.error.set(`${provider.name} isn’t set up on this Keynest server any more. Reload the page.`);
            break;
          case 'AI_TIMEOUT':
            this.error.set(`${provider.name} took too long to answer. Try again.`);
            break;
          case 'AI_DISABLED':
            this.error.set('AI explanations are disabled for this instance. Contact your Keynest administrator.');
            break;
          default:
            this.error.set('Could not get a policy explanation. Try again later.');
        }
      },
    });
  }

  /** One request. It counts as pending only once it is sent, not while the owner is asked to confirm. */
  private send(body: object, key?: string): Observable<{ explanation: string }> {
    return defer(() => {
      this.pending.set(true);
      const headers = this.auth.authHeaders();
      return this.http.post<{ explanation: string }>(`${this.apiBaseUrl}/ai/policy/explain`, body,
        { headers: key === undefined ? headers : headers.set('X-Keynest-AI-Key', key) });
    });
  }

  cancel(): void {
    this.request?.unsubscribe();
  }
}
