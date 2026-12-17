import { Component, computed, input } from '@angular/core';
import { changePasswordLink } from './site-rules';

/**
 * A "Change password on the site" link (ADR-0030 §4). It opens in a new tab without opener or referrer; Keynest
 * never fetches or checks it.
 */
@Component({
  selector: 'kn-change-password-link',
  template: `
    @if (href(); as url) {
      <a class="change-password-link" [href]="url" target="_blank" rel="noopener noreferrer"
         title="Opens the site in a new tab">Change password on the site <span aria-hidden="true">↗</span><span
         class="kn-sr-only"> (opens in a new tab)</span></a>
    }
  `,
})
export class ChangePasswordLinkComponent {
  readonly url = input<string | null>(null);
  readonly href = computed(() => changePasswordLink({ changePasswordUrl: this.url() }));
}
