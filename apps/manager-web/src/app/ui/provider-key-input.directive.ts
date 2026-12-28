import { Directive } from '@angular/core';

/**
 * The input that takes an owner's AI provider key, used for one request and never kept (ADR-0010).
 *
 * Browsers offer to save what is typed in a `type="password"` input, which would leave the key in the browser's saved
 * passwords and any device they sync to. They ignore `autocomplete="off"` there, and Firefox ignores `one-time-code`
 * too. So this is a text input that the browser draws as dots, like the password checker's sample. The `data-`
 * attributes ask password manager extensions to leave the field alone. Unlike a password input, assistive software can
 * read the characters.
 */
@Directive({
  selector: 'input[knProviderKey]',
  host: {
    type: 'text',
    style: '-webkit-text-security: disc',
    autocomplete: 'off',
    autocapitalize: 'none',
    autocorrect: 'off',
    spellcheck: 'false',
    maxlength: '4096',
    'data-1p-ignore': '',
    'data-lpignore': 'true',
    'data-bwignore': '',
  },
})
export class ProviderKeyInputDirective {}
