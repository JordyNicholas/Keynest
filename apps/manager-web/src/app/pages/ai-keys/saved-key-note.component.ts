import { Component, input, output } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { SavedAiKey, keyDate } from './saved-ai-keys';

/**
 * What an AI form shows in place of the key field when the owner has a saved key for the chosen provider (ADR-0041 §9):
 * which key the request uses, whether the provider refused it last time, and the way to another key.
 */
@Component({
  selector: 'kn-saved-key-note',
  imports: [MatButtonModule],
  template: `<p>Using your saved {{ key().providerName }} key.</p>
    @if (key().refusedAt; as refused) {
      <p class="saved-key-refused">{{ key().providerName }} refused your saved key on {{ date(refused) }}. Replace it in Account settings, or use another key once.</p>
    }
    <button mat-stroked-button type="button" class="use-another-key" [disabled]="disabled()" (click)="another.emit()">Use another key once</button>`,
  styles: `:host { display: block; margin-block-end: 0.75rem; }
    p { margin: 0 0 0.5rem; color: var(--kn-color-muted); }
    .saved-key-refused { color: var(--kn-color-danger); }`,
})
export class SavedKeyNoteComponent {
  readonly key = input.required<SavedAiKey>();
  readonly disabled = input(false);
  /** The owner wants to give another key for one request. */
  readonly another = output<void>();
  readonly date = keyDate;
}
