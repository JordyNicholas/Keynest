import { confirmBuiltInPolicy, PolicyCheck } from './password-policy-checks';

describe('confirmBuiltInPolicy', () => {
  const checks: PolicyCheck[] = [{ id: 'length', label: 'Use 15 to 128 characters', met: true }];

  it('names the operator list when the server refuses a common password', () => {
    const confirmed = confirmBuiltInPolicy(checks, false, ['password.common']);
    expect(confirmed.map(({ id, met }) => [id, met])).toEqual([['length', true], ['password.common', false]]);
  });

  it('keeps the general row for a refusal the preview cannot name', () => {
    expect(confirmBuiltInPolicy(checks, false, ['password.unknown']).at(-1)?.id).toBe('api');
    expect(confirmBuiltInPolicy(checks, true, []).map(({ id }) => id)).toEqual(['length']);
  });
});
