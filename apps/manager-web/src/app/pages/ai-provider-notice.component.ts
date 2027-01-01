import { Component, computed, input } from '@angular/core';
import { AiProviderOption } from './ai-providers';

/**
 * What an AI form shows under the provider choice before anything is sent (ADR-0042 §5 and §6): whether anybody has
 * tried this provider and model with a real key, and what the provider does with the text.
 */
@Component({
  selector: 'kn-ai-provider-notice',
  template: `@if (!provider().tried) {
      <p class="not-tried"><strong>Not tried yet.</strong> Keynest hasn’t tried {{ provider().name }}{{ provider().model ? ' with the model ' + provider().model : '' }} {{ provider().needsKey ? 'with a real key ' : '' }}yet. Check the result carefully, and tell your operator if it fails.</p>
    }
    @if (provider().notice; as notice) {
      <p>What {{ notice.company }} does with what you send:</p>
      <ul>
        <li><strong>Training:</strong> {{ notice.training }}</li>
        <li><strong>How long it’s kept:</strong> {{ notice.keeps }}</li>
        <li><strong>Where:</strong> {{ notice.place }}</li>
      </ul>
      <p>Keynest last checked <a [href]="notice.terms" target="_blank" rel="noopener noreferrer" title="Opens in a new tab">{{ notice.company }}’s terms <span aria-hidden="true">↗</span><span class="kn-sr-only"> (opens in a new tab)</span></a> on {{ checkedOn() }}.</p>
    } @else if (provider().ownServer; as network) {
      <p>Your Keynest operator set up this server, {{ network === 'private' ? 'on a private network' : 'on the public internet' }}. Keynest can’t see what it does with your text, or whether it passes it on. Its first answer can take up to a minute.</p>
    } @else {
      <p>Keynest has no notes on what {{ provider().name }} does with what you send. Check its terms first.</p>
    }`,
  styles: `:host { display: block; margin-block-end: 0.75rem; color: var(--kn-color-muted); font-size: 0.875rem; }
    p { margin: 0 0 0.5rem; }
    ul { margin: 0 0 0.5rem; padding-inline-start: 1.25rem; }
    .not-tried { padding: 0.5rem 0.75rem; border: 1px solid var(--kn-color-outline); border-radius: 0.5rem; }
    a { color: var(--kn-color-accent); overflow-wrap: anywhere; }`,
})
export class AiProviderNoticeComponent {
  readonly provider = input.required<AiProviderOption>();
  readonly checkedOn = computed(() => {
    const day = this.provider().notice?.checkedOn;
    // Noon, so that no time zone turns it into the day before.
    return day ? new Date(`${day}T12:00:00`).toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' }) : '';
  });
}
