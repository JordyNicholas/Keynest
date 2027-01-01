import { HttpClient } from '@angular/common/http';
import { Component, ElementRef, Injector, OnDestroy, Signal, afterNextRender, computed, effect, inject, signal, untracked, viewChild } from '@angular/core';
import { MatButtonModule } from '@angular/material/button';
import { RouterLink } from '@angular/router';
import { Subscription, defer, finalize } from 'rxjs';
import { AuthService } from '../../auth/auth.service';
import { API_BASE_URL } from '../../injectionTokens';
import { ProviderKeyInputDirective } from '../../ui/provider-key-input.directive';
import { SavedAiKeys, savedKeyFailure } from '../ai-keys/saved-ai-keys';
import { SavedKeyNoteComponent } from '../ai-keys/saved-key-note.component';
import { AiProviderNoticeComponent } from '../ai-provider-notice.component';
import { AiProviders } from '../ai-providers';
import { httpErrorMessage } from '../http-error-message';
import { SessionFailures } from '../session-failure';
import { ChangePasswordLinkComponent } from '../vault/change-password-link.component';
import { kindOf, kindText } from '../vault/credential-kinds';
import { AffectedItem, BreachReport, CleanedNotice, NoticeReading, PASTE_MAX_LENGTH, affectedAdvice, breachFailure, breachSearch,
  dateNote, exposedAdvice, nothingRead, noticeFailure, removedText, tidyNotice } from './breach-check';

/** A calendar day as the date field writes it, in the browser's own time zone. */
function isoDay(date: Date): string {
  return `${String(date.getFullYear()).padStart(4, '0')}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`;
}

/**
 * ADR-0045: which saved logins a breach affects. The owner enters the website or company and the date, or pastes the
 * breach email: Keynest takes private details out, shows what is left, and the chosen AI provider reads only that. What
 * it read fills the form, and nothing is searched until the owner presses the button. Everything here lives in this
 * component's memory and is dropped on sign-out, a session change and navigation away.
 */
@Component({
  selector: 'kn-breach-check',
  imports: [AiProviderNoticeComponent, ChangePasswordLinkComponent, MatButtonModule, ProviderKeyInputDirective, RouterLink, SavedKeyNoteComponent],
  templateUrl: './breach-check.component.html',
  styleUrls: ['../page-shared.css', './breach-check.component.css'],
})
export class BreachCheckPageComponent implements OnDestroy {
  private readonly http = inject(HttpClient);
  private readonly api = inject(API_BASE_URL);
  private readonly auth = inject(AuthService);
  private readonly failures = inject(SessionFailures);
  private readonly injector = inject(Injector);
  readonly ai = inject(AiProviders);
  readonly savedKeys = inject(SavedAiKeys);
  readonly maxPaste = PASTE_MAX_LENGTH;
  readonly kindOf = kindOf;
  readonly kindText = kindText;

  private readonly paste = viewChild<ElementRef<HTMLTextAreaElement>>('paste');
  private readonly sending = viewChild<ElementRef<HTMLTextAreaElement>>('sending');
  private readonly aiKey = viewChild<ElementRef<HTMLInputElement>>('aiKey');
  private readonly ask = viewChild('ask', { read: ElementRef });
  private readonly sites = viewChild<ElementRef<HTMLInputElement>>('sites');
  private readonly companies = viewChild<ElementRef<HTMLInputElement>>('companies');
  private readonly lastDay = viewChild<ElementRef<HTMLInputElement>>('lastDay');
  private readonly details = viewChild<ElementRef<HTMLElement>>('details');
  private readonly result = viewChild<ElementRef<HTMLElement>>('result');

  /** The text that would be sent, with what was taken out of it; null until the owner's paste was cleaned. */
  readonly cleaned = signal<CleanedNotice | null>(null);
  readonly length = signal(0);
  readonly tooLong = computed(() => this.length() > (this.cleaned()?.sendLimit ?? Infinity));
  readonly removed = computed(() => { const notice = this.cleaned();return notice ? removedText(notice.removed) : ''; });
  readonly cleaning = signal(false);
  readonly asking = signal(false);
  readonly busy = computed(() => this.cleaning() || this.asking() || this.savedKeys.asking());
  readonly working = computed(() => this.cleaning() ? 'Taking out private details…' : this.asking() ? `Asking ${this.providerName()}…`
    : this.savedKeys.asking() && this.savedKey() ? 'Checking your saved key…' : '');
  readonly noticeError = signal('');
  readonly reading = signal<NoticeReading | null>(null);
  /** Which provider read the notice, whatever is chosen now. */
  readonly reader = signal('');
  readonly advice = computed(() => exposedAdvice(this.reading()?.exposed));
  readonly dateHint = computed(() => { const read = this.reading();return read ? dateNote(read) : ''; });
  private readonly another = signal(false);
  readonly savedKey = computed(() => (this.another() ? null : this.savedKeys.forChosen()));
  readonly providerName = computed(() => this.ai.chosen()?.name ?? 'the AI provider');

  readonly searching = signal(false);
  readonly searchError = signal('');
  readonly report = signal<BreachReport | null>(null);
  readonly today = signal(isoDay(new Date()));
  readonly heading = computed(() => {
    const many = this.report()?.affected.length ?? 0;
    return many === 0 ? 'No saved item found' : many === 1 ? '1 saved item found' : `${many} saved items found`;
  });
  readonly searchedFor = computed(() => {
    const searched = this.report()?.searched;
    return [...searched?.sites ?? [], ...searched?.companies.map((name) => `“${name}”`) ?? []].join(', ');
  });
  readonly groups = computed(() => {
    const items = this.report()?.affected ?? [];
    return [
      { match: 'SITE', title: 'At this website', note: '', items: items.filter((item) => item.match === 'SITE') },
      { match: 'NAME', title: 'Might be the same company', note: 'Only the name matches. Check whether each one is the company in the email.',
        items: items.filter((item) => item.match !== 'SITE') },
    ].filter((group) => group.items.length);
  });

  private noticeRequest?: Subscription;
  private searchRequest?: Subscription;

  constructor() {
    let session = this.auth.token();
    effect(() => {
      const token = this.auth.token();
      untracked(() => {
        if (session !== token) { session = token;this.clear(); }
        this.ai.check();
        this.savedKeys.loadForUse();
      });
    });
    // Another provider, chosen here or because a key was saved for it: a key typed for the first one must not go to it.
    let provider: string | undefined;
    effect(() => {
      const id = this.ai.chosen()?.id;
      if (id === provider) return;
      provider = id;
      untracked(() => { this.another.set(false);this.clearKey(); });
    });
  }

  ngOnDestroy(): void { this.clear(); }

  /** ADR-0045 §3: the paste goes only to this Keynest server, which gives back the text without private details. */
  clean(): void {
    if (this.busy()) return;
    const text = this.paste()?.nativeElement.value ?? '';
    this.noticeError.set('');
    if (!text.trim()) { this.noticeError.set('Paste the email first.');return; }
    if (text.length > PASTE_MAX_LENGTH) { this.noticeError.set('Keep the text to 30,000 characters. The part that says what happened is enough.');return; }
    const session = this.auth.token();
    this.cleaning.set(true);
    this.noticeRequest = this.http.post<CleanedNotice>(`${this.api}/ai/breach/clean`, { text }, { headers: this.auth.authHeaders() })
      .pipe(finalize(() => this.cleaning.set(false))).subscribe({
        next: (notice) => { if (this.auth.token() === session) { this.showCleaned(notice);this.focusSending(); } },
        error: (failure) => this.noticeFailed(failure, session),
      });
  }

  /**
   * ADR-0045 §4: sends the text in the box and nothing else. The server sends it on only if it is clean; when an edit
   * brought something back, nothing was sent and the box shows the text cleaned again. A key given for this request is
   * cleared at once.
   */
  read(): void {
    const box = this.sending()?.nativeElement;
    if (!box || this.busy()) return;
    const usesSaved = this.savedKey() !== null;
    // None for a server the operator set to need none (ADR-0042 §4).
    const key = usesSaved ? null : this.ai.chosen()?.needsKey === false ? undefined : this.aiKey()?.nativeElement.value ?? '';
    this.clearKey();
    const provider = this.ai.chosen()?.id;
    const name = this.providerName();
    const text = tidyNotice(box.value);
    box.value = text;
    this.typed(text);
    if (!text) { this.noticeError.set('There is no text left to send.');return; }
    if (this.tooLong()) return;
    if (!provider) { this.noticeError.set('Choose an AI provider first.');return; }
    if (typeof key === 'string' && !/^[\x21-\x7e]{1,4096}$/.test(key)) { this.noticeError.set(`Enter the ${name} API key without spaces.`);return; }
    const session = this.auth.token();
    const send = () => defer(() => {
      this.asking.set(true);
      const headers = this.auth.authHeaders();
      const body = { providerId: provider, text };
      return this.http.post<NoticeReading>(`${this.api}/ai/breach/read`, key === null ? { ...body, savedKey: true } : body,
        { headers: key == null ? headers : headers.set('X-Keynest-AI-Key', key) });
    });
    this.noticeRequest = (usesSaved ? this.savedKeys.use(send) : send()).pipe(finalize(() => this.asking.set(false))).subscribe({
      next: (answer) => { if (this.auth.token() === session) this.show(answer, name); },
      error: (failure) => this.noticeFailed(failure, session, name, usesSaved),
    });
  }

  private show(answer: NoticeReading, name: string): void {
    if (!answer.sent && answer.cleaned) {
      this.showCleaned(answer.cleaned);
      this.noticeError.set('Nothing was sent. Keynest took out more of the text, so read it again, then press Read the email.');
      this.focusSending();
      return;
    }
    if (!answer.found) { this.reading.set(null);this.noticeError.set(nothingRead(answer.reason, name));return; }
    this.reading.set(answer);
    this.reader.set(name);
    this.report.set(null);
    this.searchError.set('');
    // A comma separates names in the form, so "Acme, Inc." goes in as "Acme Inc.". The server's day can be one ahead.
    this.today.set(isoDay(new Date()));
    const lastDay = answer.lastDay && answer.lastDay > this.today() ? this.today() : answer.lastDay ?? '';
    this.fill((answer.sites ?? []).join(', '), (answer.companies ?? []).map((name) => name.replace(/,\s*/g, ' ')).join(', '), lastDay);
    this.focus(this.details);
  }

  private showCleaned(notice: CleanedNotice): void {
    this.cleaned.set(notice);
    // The box may hold an edit of an equal text, which the binding alone wouldn't replace.
    const box = this.sending()?.nativeElement;
    if (box) box.value = notice.text;
    this.length.set(notice.text.length);
  }

  private noticeFailed(failure: { status?: number; error?: { error?: unknown } | null }, session: string | null, name?: string, usedSaved = false): void {
    if (this.auth.token() !== session) return;
    const code = failure?.error?.error;
    this.noticeError.set(this.failures.stale(failure as never) || (usedSaved && savedKeyFailure(code, name ?? ''))
      || noticeFailure(failure?.status ?? 0, code, name));
  }

  typed(text: string): void {
    this.length.set(text.length);
    this.noticeError.set('');
  }

  startAgain(): void {
    this.clearNotice();
    this.focus(this.paste);
  }

  chooseProvider(id: string): void { this.ai.choose(id); }

  useAnotherKey(): void {
    this.another.set(true);
    this.focus(this.aiKey);
  }

  useSavedKey(): void {
    this.another.set(false);
    afterNextRender(() => (this.ask()?.nativeElement as HTMLElement | undefined)?.focus(), { injector: this.injector });
  }

  /** ADR-0045 §5: the search runs on this Keynest server, with no AI. */
  search(): void {
    if (this.searching()) return;
    this.today.set(isoDay(new Date()));
    const asked = breachSearch(this.sites()?.nativeElement.value ?? '', this.companies()?.nativeElement.value ?? '',
      this.lastDay()?.nativeElement.value ?? '', this.today());
    this.report.set(null);
    if (typeof asked === 'string') { this.searchError.set(asked);return; }
    this.searchError.set('');
    const session = this.auth.token();
    this.searching.set(true);
    this.searchRequest = this.http.post<BreachReport>(`${this.api}/vault/breach-check`, asked, { headers: this.auth.authHeaders() })
      .pipe(finalize(() => this.searching.set(false))).subscribe({
        next: (report) => { if (this.auth.token() === session) { this.report.set(report);this.focus(this.result); } },
        error: (failure) => {
          if (this.auth.token() !== session) return;
          this.searchError.set(this.failures.stale(failure) || breachFailure(failure?.status ?? 0, failure?.error?.code)
            || httpErrorMessage(failure?.status ?? 0, 'search your Vault'));
          if (failure?.status === 401) this.auth.clearSession();
        },
      });
  }

  adviceFor(item: AffectedItem): string {
    return affectedAdvice(item, (value) => new Date(value).toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' }));
  }

  /** A day without a time, which has no time zone to move it by. */
  day(value: string): string {
    return new Date(`${value}T00:00:00`).toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric' });
  }

  private focus(target: Signal<ElementRef<HTMLElement> | undefined>): void {
    afterNextRender(() => target()?.nativeElement.focus(), { injector: this.injector });
  }

  /** Opens at the first line: a browser puts the cursor of a filled box at its end, which would hide the start of what is sent. */
  private focusSending(): void {
    afterNextRender(() => {
      const box = this.sending()?.nativeElement;
      box?.setSelectionRange(0, 0);
      box?.focus();
      if (box) box.scrollTop = 0;
    }, { injector: this.injector });
  }

  private fill(sites: string, companies: string, lastDay: string): void {
    for (const [field, value] of [[this.sites(), sites], [this.companies(), companies], [this.lastDay(), lastDay]] as const)
      if (field) field.nativeElement.value = value;
  }

  private clearKey(): void {
    const field = this.aiKey()?.nativeElement;
    if (field) field.value = '';
  }

  private clearNotice(): void {
    this.noticeRequest?.unsubscribe();
    for (const box of [this.paste(), this.sending()]) if (box) box.nativeElement.value = '';
    this.clearKey();
    this.cleaned.set(null);
    this.length.set(0);
    this.reading.set(null);
    this.noticeError.set('');
  }

  private clear(): void {
    this.clearNotice();
    this.searchRequest?.unsubscribe();
    this.report.set(null);
    this.searchError.set('');
    this.fill('', '', '');
  }
}
