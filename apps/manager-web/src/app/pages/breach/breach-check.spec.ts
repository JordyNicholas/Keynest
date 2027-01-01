import { AffectedItem, BreachStatus, NoticeReading, affectedAdvice, breachFailure, breachSearch, dateNote, exposedAdvice, noticeFailure,
  nothingRead, removedText, splitNames, tidyNotice } from './breach-check';

const today = '2026-12-31';

describe('Breach check texts and search (ADR-0045)', () => {
  it('says what was taken out, and when nothing was', () => {
    const none = { links: 0, emails: 0, usernames: 0, numbers: 0, codes: 0, names: 0 };
    expect(removedText(none)).toBe('Keynest found nothing to take out.');
    expect(removedText({ ...none, links: 2, emails: 1 })).toBe('Taken out: 2 links, 1 email address.');
    expect(removedText({ links: 1, emails: 2, usernames: 1, numbers: 1, codes: 2, names: 1 }))
      .toBe('Taken out: 1 link, 2 email addresses, 1 username, 1 number, 2 codes or passwords, 1 name in a greeting.');
  });

  it('tidies only the spaces and lines an edit leaves behind', () => {
    expect(tidyNotice('  Acme  was breached. \r\n\r\n\r\n\r\n On 3 May 2026. \n')).toBe('Acme was breached.\n\nOn 3 May 2026.');
    expect(tidyNotice('One\n\nTwo')).toBe('One\n\nTwo');
    expect(tidyNotice(' \n ')).toBe('');
  });

  it('splits names and builds the search', () => {
    expect(splitNames('acme.com, acme.org;\n shop.example ,')).toEqual(['acme.com', 'acme.org', 'shop.example']);
    expect(breachSearch('acme.com', 'Acme', '2026-05-03', today)).toEqual({ sites: ['acme.com'], companies: ['Acme'], lastDay: '2026-05-03' });
    expect(breachSearch('', 'Acme', '', today)).toEqual({ sites: [], companies: ['Acme'], lastDay: null });
    expect(breachSearch('https://acme.com/login', '', today, today)).toEqual({ sites: ['https://acme.com/login'], companies: [], lastDay: today });
  });

  it('refuses a search the server would refuse, and says why', () => {
    expect(breachSearch(' , ', '', '', today)).toBe('Enter the website or the company first.');
    expect(breachSearch('a.com,b.com,c.com,d.com,e.com,f.com', '', '', today)).toContain('at most five');
    expect(breachSearch('', 'x'.repeat(101), '', today)).toContain('100 characters');
    expect(breachSearch('Acme Travel', '', '', today)).toContain('“Acme Travel” isn’t a website name');
    expect(breachSearch('acme.com', '', '2027-01-01', today)).toBe('The day can’t be in the future.');
  });

  it('advises by what the email says was exposed, and says nothing for the rest', () => {
    expect(exposedAdvice(undefined)).toEqual([]);
    expect(exposedAdvice({ passwords: 'NOT_SAID', paymentDetails: 'NOT_EXPOSED', idNumbers: 'NOT_SAID', contactDetails: 'NOT_EXPOSED' })).toEqual([]);
    expect(exposedAdvice({ passwords: 'NOT_EXPOSED', paymentDetails: 'NOT_SAID', idNumbers: 'NOT_SAID', contactDetails: 'NOT_SAID' })[0]).toContain('still the safe choice');
    const all = exposedAdvice({ passwords: 'EXPOSED', paymentDetails: 'EXPOSED', idNumbers: 'EXPOSED', contactDetails: 'EXPOSED' });
    expect(all).toHaveLength(4);
    expect(all.every((line) => line.startsWith('The email says'))).toBe(true);
  });

  it('says when a date is missing or only a month or a year', () => {
    const read: NoticeReading = { sent: true, found: true };
    expect(dateNote(read)).toContain('no clear date');
    expect(dateNote({ ...read, lastDay: '2026-05-31', precision: 'MONTH' })).toContain('only the month');
    expect(dateNote({ ...read, lastDay: '2026-12-31', precision: 'YEAR' })).toContain('only the year');
    expect(dateNote({ ...read, lastDay: '2026-05-03', precision: 'DAY' })).toBe('');
  });

  it('puts fixed codes into words and never shows an unknown one', () => {
    expect(nothingRead('NO_COMPANY', 'OpenAI')).toContain('OpenAI found no company');
    expect(nothingRead('<b>', 'OpenAI')).toContain('didn’t read this as a breach email');
    for (const code of ['AI_CREDENTIAL_INVALID', 'AI_DISABLED', 'AI_PROVIDER_UNSUPPORTED', 'AI_INVALID_OUTPUT', 'AI_RATE_LIMITED',
      'AI_CAPACITY_LIMITED', 'AI_INVALID_REQUEST', 'AI_REQUEST_TOO_LARGE', 'AI_TIMEOUT', 'something-else'])
      expect(noticeFailure(500, code)).not.toContain(code);
    expect(noticeFailure(401, undefined)).toContain('Sign in again');
    expect(noticeFailure(403, undefined)).toContain('refused');
    expect(noticeFailure(429, undefined)).toContain('Wait a minute');
    expect(breachFailure(400, 'VAULT_BREACH_CHECK_INVALID')).toContain('Check the website name');
    expect(breachFailure(429, 'VAULT_HEALTH_BUSY')).toContain('already running');
    expect(breachFailure(503, 'VAULT_ANCHOR_UNAVAILABLE')).toContain('searched nothing');
    expect(breachFailure(500, 'other')).toBe('');
  });

  it('says what to do about an item, by its dates and its kind', () => {
    const date = (value: string) => value.slice(0, 10);
    const item = (status: BreachStatus, kind = 'login', lastChangedAt: string | null = null): AffectedItem =>
      ({ id: '1', label: 'Acme', kind, match: 'SITE', status, lastChangedAt, addedAt: '2026-01-02T00:00:00Z', sharedWith: [] });
    expect(affectedAdvice(item('CHANGE'), date)).toBe('Change this password. Added on 2026-01-02 and not changed in Keynest since.');
    expect(affectedAdvice(item('CHANGE', 'login', '2026-03-04T00:00:00Z'), date)).toBe('Change this password. Last changed in Keynest on 2026-03-04.');
    expect(affectedAdvice(item('CHANGED_SINCE', 'login', '2026-06-07T00:00:00Z'), date)).toContain('Changed in Keynest on 2026-06-07, after the breach. If you used the old password');
    expect(affectedAdvice(item('CHANGED_SINCE', 'api-token', '2026-06-07T00:00:00Z'), date)).toBe('Changed in Keynest on 2026-06-07, after the breach.');
    expect(affectedAdvice(item('ADDED_SINCE'), date)).toContain('can’t tell how old it is');
    expect(affectedAdvice(item('NO_DATE'), date)).toContain('Without a date');
    expect(affectedAdvice(item('CHANGE', 'recovery-codes'), date)).toContain('Replace these recovery codes');
    expect(affectedAdvice(item('CHANGE', 'authenticator-key'), date)).toContain('Replace this authenticator key');
  });
});
