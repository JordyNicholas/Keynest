import { Component, computed, input, output } from '@angular/core';
import { DatePipe } from '@angular/common';
import { MatButtonModule } from '@angular/material/button';
import { RouterLink } from '@angular/router';
import { IconComponent } from '../../ui/icon.component';
import { VaultItem } from './vault-item';
import { ChangePasswordLinkComponent } from './change-password-link.component';
import { kindOf, kindText, recoveryCodes } from './credential-kinds';

/** Explicit item actions; secret lifetime and all requests remain with the Vault page. */
@Component({
  selector: 'kn-vault-item-details',
  imports: [ChangePasswordLinkComponent, DatePipe, MatButtonModule, RouterLink, IconComponent],
  templateUrl: './vault-item-details.component.html',
  styleUrl: './vault-item-details.component.css',
})
export class VaultItemDetailsComponent {
  readonly item = input.required<VaultItem>();
  readonly secret = input('');
  readonly remaining = input(0);
  readonly revealSeconds = input(15);
  readonly pending = input(false);
  readonly revealing = input(false);
  /** The site's change-password page (ADR-0030 §4), found by the Vault page; null hides the link. */
  readonly changePasswordUrl = input<string | null>(null);
  /** False in browser-cookie builds (#413): edit, rotate and delete still need a bearer session. */
  readonly editable = input(true);
  /** The generation the shown list was revealed at; marking a recovery code used needs it (ADR-0031 §5). */
  readonly generation = input<number | null>(null);
  readonly reveal = output<void>();
  readonly conceal = output<void>();
  readonly remove = output<void>();
  /** The position of a recovery code to mark used, counted from 0 in the revealed list. */
  readonly useCode = output<number>();

  readonly kind = computed(() => kindOf(this.item().kind));
  readonly text = computed(() => kindText[this.kind()]);
  /** The secret's name inside a sentence or a button's spoken label. */
  readonly secretName = computed(() => this.kind() === 'login' ? 'password' : this.text().secret.toLowerCase());
  /** The revealed recovery codes, one per line, as the server counts them. */
  readonly codes = computed(() => this.kind() === 'recovery-codes' && this.secret() ? recoveryCodes(this.secret()) : []);
}
