import { Directive } from '@angular/core';
import { MaskedInputDirective } from './masked-input.directive';

/**
 * The input that takes an owner's AI provider key, used for one request and never kept (ADR-0010).
 *
 * It is a masked input, so that browsers don't offer to save the key as a password, and it needs a form of the kind
 * `MaskedInputDirective` describes. That form must not hold a password: inside such a form, give the input a small form
 * of its own through the `form` attribute, and stop that form's submit from reaching the outer one.
 */
@Directive({
  selector: 'input[knProviderKey]',
  hostDirectives: [MaskedInputDirective],
  host: { maxlength: '4096' },
})
export class ProviderKeyInputDirective {}
