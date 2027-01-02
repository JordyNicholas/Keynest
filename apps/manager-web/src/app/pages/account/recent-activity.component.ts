import { DatePipe } from '@angular/common';
import { Component, DestroyRef, inject, OnInit, signal } from '@angular/core';
import { HttpClient } from '@angular/common/http';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { timeout } from 'rxjs';
import { API_BASE_URL } from '../../injectionTokens';
import { AuthService } from '../../auth/auth.service';

export type ActivityEvent = { occurredAt: string; action: string; outcome: string };

const LABELS: Record<string, string> = {
  VAULT_REVEAL: 'Revealed a password', VAULT_CREATE: 'Added an item', VAULT_UPDATE: 'Changed an item',
  VAULT_DELETE: 'Moved an item to Recently deleted', VAULT_BATCH_DELETE: 'Moved several items to Recently deleted',
  VAULT_RECOVER: 'Recovered an item', VAULT_DELETE_PERMANENTLY: 'Deleted items for good', VAULT_EXPORT_DOWNLOAD: 'Downloaded a backup',
  VAULT_EXPORT_PREVIEW: 'Prepared a backup', VAULT_RESTORE_APPLY: 'Restored a backup', VAULT_RESTORE_PREVIEW: 'Checked a backup',
  VAULT_HEALTH_CHECK: 'Checked password health', BROWSER_LOGIN: 'Signed in', AUTH_LOGIN: 'Signed in with a token',
  AUTH_SECOND_FACTOR: 'Signed in with a two-step code', BROWSER_LOGOUT: 'Signed out', BROWSER_LOGOUT_ALL: 'Signed out everywhere',
  AUTH_LOGOUT_ALL: 'Signed out everywhere', BROWSER_PASSWORD: 'Changed the password', AUTH_PASSWORD_CHANGE: 'Changed the password',
  BROWSER_UNLOCK: 'Confirmed the password to reveal more', SECOND_FACTOR_ENABLE: 'Turned on two-step sign-in',
  SECOND_FACTOR_DISABLE: 'Turned off two-step sign-in', SECOND_FACTOR_RECOVERY_CODES: 'Made new recovery codes',
  AUTH_SECOND_FACTOR_RECOVERY_CODE: 'Signed in with a recovery code', AUTH_LOGOUT: 'Signed out', SECOND_FACTOR_SETUP: 'Started setting up two-step sign-in',
  OWNER_VERIFICATION_REQUEST: 'Asked for a verification email', OWNER_VERIFICATION_CONFIRM: 'Verified the email address',
  AUTH_SECOND_FACTOR_PASSKEY: 'Signed in with a passkey', BROWSER_UNLOCK_PASSKEY: 'Used a passkey to reveal more',
  BROWSER_UNLOCK_RECOVERY_CODE: 'Used a recovery code to reveal more', PASSKEY_ADD: 'Added a passkey',
  PASSKEY_RENAME: 'Renamed a passkey', PASSKEY_REMOVE: 'Removed a passkey', PASSKEY_REQUIRED_ON: 'Turned on Passkey required',
  PASSKEY_REQUIRED_OFF: 'Turned off Passkey required', PASSKEY_COUNTER_REFUSED: 'Refused a passkey that may be a copy',
  AI_KEY_SAVE: 'Saved an AI provider key', AI_KEY_REMOVE: 'Removed a saved AI provider key',
  AI_KEY_CONFIRM: 'Entered a code for the saved AI key', AI_KEY_CONFIRM_PASSKEY: 'Used a passkey to confirm the saved AI key',
  RUN_TOKEN_CREATE: 'Made a run token', RUN_TOKEN_REVOKE: 'Ended a run token',
  AGENT_APPROVE: 'Approved an AI agent', AGENT_CONNECT: 'An AI agent connected', AGENT_END: 'An AI agent was disconnected',
  AGENT_HELPER_START: 'Started a helper for agents', AGENT_HELPER_END: 'A helper for agents stopped',
  AGENT_TASK_ALLOW: 'Allowed a command for agents', AGENT_ASK_ALLOW: 'Let an AI agent ask to run commands',
  AGENT_RUN_APPROVE: 'Approved a run for an AI agent', AGENT_RUN_RELEASE: 'A helper got the logins of an approved run',
  AGENT_RUN_END: 'A run for an AI agent ended',
  ACCOUNT_POLICY_PREVIEW: 'Checked the impact of new password rules',
};

/** Why an entry did not succeed: refused by Keynest, or failed on its side. */
export function outcomeNote(outcome: string): string {
  return outcome === 'SUCCESS' ? '' : outcome === 'REJECTED' ? 'refused' : outcome === 'ERROR' ? 'failed' : 'unclear';
}

/** A readable name for a security event's action; unknown actions keep their name in plain words. */
export function activityLabel(action: string): string {
  return LABELS[action] ?? action.toLowerCase().replace(/_/g, ' ').replace(/^./, first => first.toUpperCase());
}

/**
 * ADR-0033 §2: this account's own security events of the last seven days, newest first, so the owner can spot reveals
 * or changes they did not make. Only time, action and outcome are shown; the server keeps no more.
 */
@Component({
  selector: 'kn-recent-activity',
  imports: [DatePipe],
  template: `@if (state() === 'loading') { <p role="status">Loading recent activity…</p> }
    @else if (state() === 'failed') { <p role="alert">Recent activity is unavailable right now.</p> }
    @else {
      <p>{{ reveals() === 1 ? '1 password was' : reveals() + ' passwords were' }} revealed on this account in the last seven days.</p>
    }
    @if (state() === 'ready' && !events().length) { <p>No activity in the last seven days.</p> }
    @else if (state() === 'ready') {
      <p>The last seven days, newest first. The newest action can take a moment to appear. If you see something you did not do,
        change your password and sign out everywhere.</p>
      <ul class="activity">
        @for (event of events(); track $index) {
          <li><time [attr.datetime]="event.occurredAt">{{ event.occurredAt | date: 'medium' }}</time>:
            {{ label(event.action) }}@if (outcomeNote(event.outcome)) { <span> ({{ outcomeNote(event.outcome) }})</span> }</li>
        }
      </ul>
    }`,
})
export class RecentActivityComponent implements OnInit {
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly auth = inject(AuthService);
  private readonly destroyRef = inject(DestroyRef);
  readonly state = signal<'loading' | 'ready' | 'failed'>('loading');
  readonly events = signal<ActivityEvent[]>([]);
  readonly reveals = signal(0);
  readonly outcomeNote = outcomeNote;
  readonly label = activityLabel;

  ngOnInit(): void {
    this.http.get<{ events?: unknown; reveals?: unknown }>(`${this.api}/account/activity`, { headers: this.auth.authHeaders() })
      .pipe(timeout(15000), takeUntilDestroyed(this.destroyRef)).subscribe({
        next: body => {
          const events = Array.isArray(body?.events) ? body.events.filter((event): event is ActivityEvent =>
            typeof event?.occurredAt === 'string' && typeof event?.action === 'string' && typeof event?.outcome === 'string')
            : [];
          const reveals = (body as { reveals?: unknown })?.reveals;
          this.reveals.set(typeof reveals === 'number' && Number.isInteger(reveals) && reveals >= 0 ? reveals : 0);
          this.events.set(events.slice(0, 50));this.state.set('ready');
        },
        error: () => this.state.set('failed'),
      });
  }
}
