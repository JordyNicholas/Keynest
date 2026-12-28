import { HttpClient } from '@angular/common/http';
import { Component, DestroyRef, computed, inject, signal } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { MatButtonModule } from '@angular/material/button';
import { Router } from '@angular/router';
import { InlineErrorComponent } from '../inline-error.component';
import { finalize, Subscription } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { AiProviders, freeTierNote } from '../ai-providers';
import { ProviderKeyInputDirective } from '../../ui/provider-key-input.directive';

@Component({
  selector: 'kn-policy-explanation',
  imports: [InlineErrorComponent, MatButtonModule, ProviderKeyInputDirective],
  templateUrl: './policy-explanation.component.html',
  styleUrls: ['../page-shared.css', './policy-explanation.component.css'],
})
export class PolicyExplanationComponent {
  private readonly http = inject(HttpClient);
  private readonly auth = inject(AuthService);
  private readonly router = inject(Router);
  private readonly apiBaseUrl = inject(API_BASE_URL);
  private readonly destroyRef = inject(DestroyRef);
  private request?: Subscription;

  constructor() {
    this.ai.check();
  }

  /** The providers this server offers and the owner's choice, shared with rule suggestions (ADR-0040 §3). */
  readonly ai = inject(AiProviders);
  readonly providerName = computed(() => this.ai.chosen()?.name ?? 'AI provider');
  readonly freeTier = computed(() => freeTierNote(this.ai.chosen()));
  readonly policyId = 'keynest.default.v1';
  readonly pending = signal(false);
  readonly error = signal('');

  explain(event: Event, keyInput: HTMLInputElement): void {
    event.preventDefault();
    const session = this.auth.token();
    const provider = this.ai.chosen();
    if (this.pending() || !session || !provider || !keyInput.reportValidity()) return;
    if (!/^[\x21-\x7e]{1,4096}$/.test(keyInput.value)) {
      keyInput.value = '';
      this.error.set(`Enter the ${provider.name} API key without spaces.`);
      return;
    }

    const headers = this.auth.authHeaders().set('X-Keynest-AI-Key', keyInput.value);
    keyInput.value = '';
    this.error.set('');
    this.pending.set(true);

    this.request = this.http.post<{ explanation: string }>(
      `${this.apiBaseUrl}/ai/policy/explain`,
      { providerId: provider.id, policyId: this.policyId },
      { headers },
    ).pipe(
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
      error: ({ error }) => {
        if (this.auth.token() !== session) return;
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

  cancel(): void {
    this.request?.unsubscribe();
  }
}
