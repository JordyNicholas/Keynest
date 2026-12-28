import { Directive } from '@angular/core';

/**
 * The input that takes an owner's AI provider key, used for one request and never kept (ADR-0010).
 *
 * Browsers offer to save what is typed in a `type="password"` input, which would leave the key in the browser's saved
 * passwords and any device they sync to. They ignore `autocomplete="off"` there, and Firefox ignores `one-time-code`
 * too. So this is a text input that the browser draws as dots, like the password checker's sample. As a text input it
 * needs `one-time-code`, or Chrome can save the key as the username of a password typed after it. The `data-`
 * attributes ask password manager extensions to leave the field alone. Unlike a password input, assistive software can
 * read the characters.
 *
 * The input must belong to a form with `autocomplete="off"`. Otherwise Chrome and Edge write the key to their session
 * files on disk within seconds, to restore tabs. `off` on the input itself would stop that too, but it would replace
 * `one-time-code`. The form must not hold a password either: inside such a form, give the input a small form of its own
 * through the `form` attribute, and stop that form's submit from reaching the outer one.
 */
@Directive({
  selector: 'input[knProviderKey]',
  host: {
    type: 'text',
    style: '-webkit-text-security: disc',
    autocomplete: 'one-time-code',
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
