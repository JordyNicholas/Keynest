import { Component, inject } from '@angular/core';
import { RunTokens } from './run-tokens';

/**
 * ADR-0043 §5: before a step that signs the owner out elsewhere, says how many run tokens it also ends. Shows nothing
 * for an owner without any, and a general sentence while Keynest doesn't know.
 */
@Component({
  selector: 'kn-run-tokens-ending',
  template: `@if (!tokens.loaded() || tokens.failed()) {
      <p class="run-tokens-ending">This also ends your run tokens, if you have any. Scripts that use one stop working until you give them a new one.</p>
    } @else if (tokens.tokens().length; as count) {
      <p class="run-tokens-ending">This also ends your {{ count === 1 ? 'run token' : count + ' run tokens' }}. Scripts that use {{ count === 1 ? 'it' : 'them' }} stop working until you give them a new one.</p>
    }`,
})
export class RunTokensEndingComponent {
  readonly tokens = inject(RunTokens);
  constructor() { this.tokens.load(); }
}
