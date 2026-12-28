import { Directive } from '@angular/core';

/**
 * An input for a secret that must not end up in the browser's saved passwords, such as a backup passphrase.
 *
 * Browsers offer to save what is typed in a `type="password"` input, which would leave a copy in the browser's saved
 * passwords and any device they sync to. They ignore `autocomplete="off"` there, and Firefox ignores `one-time-code`
 * too. So this is a text input that the browser draws as dots, like the password checker's sample. As a text input it
 * needs `one-time-code`, or Chrome can save the secret as the username of a password typed after it. The `data-`
 * attributes ask password manager extensions to leave the field alone. Unlike a password input, assistive software can
 * read the characters.
 *
 * The input must belong to a form with `autocomplete="off"`. Otherwise Chrome and Edge write the secret to their session
 * files on disk within seconds, to restore tabs. `off` on the input itself would stop that too, but it would replace
 * `one-time-code`.
 *
 * Don't use it for a password that the owner's password manager should fill, such as the Keynest account password.
 */
@Directive({
  selector: 'input[knMasked]',
  host: {
    type: 'text',
    style: '-webkit-text-security: disc',
    autocomplete: 'one-time-code',
    autocapitalize: 'none',
    autocorrect: 'off',
    spellcheck: 'false',
    'data-1p-ignore': '',
    'data-lpignore': 'true',
    'data-bwignore': '',
  },
})
export class MaskedInputDirective {}
